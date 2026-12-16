//
//  CameraPreview.kt — lecodes-plugins/camera
//
//  The ONE camera preview behind both surfaces of the plugin (contract.d.ts), the Kotlin twin of
//  CameraPreview.swift: the fullscreen view "camera" (CameraViewInstance) and the host node "camera"
//  (CameraNodeInstance, a box of a screen's layout — LeCodesCameraPlugin.kt) each wrap one: a
//  Camera2 SurfaceView with an aspect-fill layout override, JPEG still capture, facing-mode
//  switching, and the flash (the contract's `flashMode`): fired for a photo — the camera's auto
//  exposure owns it ("on" / "auto"), metered by a pre-flash before the shot — or lit as a lamp
//  ("torch": FLASH_MODE_TORCH of the preview's own request; CameraManager.setTorchMode, the `torch`
//  plugin's way, is refused under an open camera). The surfaces differ only in WHEN it starts (LeCodesCameraPlugin.kt says why):
//  `start()` once, and from then on the camera is open while the surface exists. The permission is
//  granted before `start()` (the View's by the SDK's prepare path, the node's by its instance).
//
//  A video (VideoTake.kt) is one more target of the capture session: the session is configured anew
//  with the recorder's surface when a recording starts and without it when it ends.
//

package io.letary.lecodes.plugins.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

enum class CameraFacingMode { FRONT, BACK }

internal fun Facing?.mode() = if (this == Facing.FRONT) CameraFacingMode.FRONT else CameraFacingMode.BACK

@SuppressLint("ViewConstructor")
class CameraPreview(
    context: Context,
    private var facingMode: CameraFacingMode = CameraFacingMode.BACK,
    /** What the flash is set to do: it does, wherever the camera shown has one. */
    private var flashMode: FlashMode = FlashMode.OFF
) : SurfaceView(context), SurfaceHolder.Callback {

    /** The preview could not start or stopped, as the app reads it (the contract's `error`). Main thread. */
    var onError: ((String) -> Unit)? = null

    /** The zoom the camera just opened can do (the contract's `zoomRange`). On the camera's thread,
     *  before the switch that opened it is answered. */
    var onZoomRange: ((Range<Float>) -> Unit)? = null

    /** The recording stopped on its own (the contract's `recordingEnded`). Main thread. */
    var onRecordingEnded: ((RecordingEndReason) -> Unit)? = null

    // region Private fields

    /** `start()` ran: the camera opens whenever the surface exists. */
    private var started = false
    private var didShutdown = false

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var currentSurface: Surface? = null
    private var photoCallback: ((ByteArray?) -> Unit)? = null

    /** The zoom asked for, 1 = the main lens; a camera shows the nearest it can. */
    @Volatile private var zoom = 1f
    /** What the camera opened can do. */
    @Volatile private var zoomRange = Range(1f, 1f)

    /** The flash's metering in progress ([meter]): the preview's requests carry it, or a zoom
     *  written meanwhile would drop it and the photo with it. */
    @Volatile private var metering: CameraCaptureSession.CaptureCallback? = null

    /** The video being recorded, or recorded and not taken yet (written on the main thread). */
    @Volatile private var take: VideoTake? = null
    /** The recorder's surface while the session draws to it. */
    @Volatile private var videoSurface: Surface? = null
    /** The session asked for last: the callbacks of one replaced before it was ready are stale. */
    private val configuring = AtomicInteger()

    /** A switch of the camera in flight: settled with null when the new camera's preview runs, with
     *  [FAILED] when it could not be opened (set on the main thread, settled on the camera's). */
    private val switching = AtomicReference<((String?) -> Unit)?>(null)

    // endregion

    // region Capture size

    private val captureWidth = 1920
    private val captureHeight = 1080

    // endregion

    // region Init

    init {
        holder.addCallback(this)
        holder.setFixedSize(captureWidth, captureHeight)
    }

    // endregion

    // region Layout

    override fun layout(l: Int, t: Int, r: Int, b: Int) {
        val viewW = r - l
        val viewH = b - t
        if (viewW == 0 || viewH == 0) { super.layout(l, t, r, b); return }

        val previewW = if (viewW < viewH) captureHeight else captureWidth
        val previewH = if (viewW < viewH) captureWidth else captureHeight

        val scale = maxOf(viewW.toFloat() / previewW, viewH.toFloat() / previewH)

        val scaledW = (previewW * scale).roundToInt()
        val scaledH = (previewH * scale).roundToInt()

        val offsetX = (scaledW - viewW) / 2
        val offsetY = (scaledH - viewH) / 2

        super.layout(l - offsetX, t - offsetY, l - offsetX + scaledW, t - offsetY + scaledH)
    }

    // endregion

    // region SurfaceHolder.Callback

    override fun surfaceCreated(holder: SurfaceHolder) {
        currentSurface = holder.surface
        if (started && !didShutdown) open(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        close()
        currentSurface = null
    }

    // endregion

    // region Public API

    /** Open the camera of the facing mode written last, now when the surface exists, else when it
     *  comes. Once; nothing after [shutdown]. */
    fun start() {
        if (started || didShutdown) return
        started = true
        currentSurface?.let { open(it) }
    }

    /** Explicit teardown (the instance's destroy): the camera closes and stays closed. Idempotent. */
    fun shutdown() {
        didShutdown = true
        onError = null
        onRecordingEnded = null
        close()
        take?.discard()
        take = null
        settleSwitch(FAILED)
    }

    /** Switch the camera. [done] hears null once the camera asked for is the one shown (at once
     *  before [start], which opens it, and while there is no surface to show it on), [UNAVAILABLE]
     *  — nothing changed — when the device has no camera of that facing, [FAILED] when it could not
     *  be opened, [BUSY] — nothing changed — while a video is recorded; on the camera's thread or
     *  this one. */
    fun cameraSetFacingMode(mode: CameraFacingMode, done: (String?) -> Unit) {
        if (facingMode == mode) return done(null)
        if (take.let { it != null && it.state != VideoTake.State.ENDED }) return done(BUSY)
        val there = try { getCameraId(mode) != null } catch (e: Exception) { false }
        if (!there) return done(UNAVAILABLE)
        facingMode = mode
        val surface = currentSurface
        if (!started || didShutdown || surface == null) return done(null)
        settleSwitch(FAILED)   // a switch before this one, still in flight, gives way
        switching.set(done)
        closeCamera()
        openCamera(surface)
    }

    /** The node's prop: the same switch, a facing the device lacks said to [onError]. */
    fun cameraSetFacingMode(mode: CameraFacingMode) = cameraSetFacingMode(mode) { problem ->
        if (problem == UNAVAILABLE) main.post {
            if (!didShutdown) onError?.invoke("no ${if (mode == CameraFacingMode.FRONT) "front" else "back"} camera on this device")
        }
    }

    /** Set what the flash does: null, or [UNAVAILABLE] — nothing changed — when [strict] and the
     *  camera shown has no flash. Not strict (what a camera starts with), and before [start], the
     *  mode is kept for the camera that has one. */
    fun cameraSetFlashMode(mode: FlashMode, strict: Boolean = false): String? {
        if (flashMode == mode) return null
        if (strict && mode != FlashMode.OFF) {
            val there = try { getCameraId(facingMode)?.let { hasFlash(it) } == true } catch (e: Exception) { false }
            if (!there) return UNAVAILABLE
        }
        flashMode = mode
        refresh()
        return null
    }

    /** Zoom: the nearest the camera can show; before [start] the one it opens with. */
    fun cameraSetZoom(value: Double) {
        zoom = value.toFloat()
        refresh()
    }

    /** The zoom to start with: nothing once started. */
    fun setFirstZoom(value: Double) {
        if (!started) zoom = value.toFloat()
    }

    /** The preview's request anew, with the settings as they are now. */
    private fun refresh() {
        val surface = currentSurface ?: return
        val session = captureSession ?: return
        try {
            session.setRepeatingRequest(previewRequest(surface) ?: return, metering, backgroundHandler)
        } catch (e: Exception) {
            // The session is closing (a switch, the surface gone): the next preview reads the settings.
        }
    }

    fun takePhoto(callback: (ByteArray?) -> Unit) {
        val session = captureSession ?: run { callback(null); return }
        val reader = imageReader ?: run { callback(null); return }
        val device = cameraDevice ?: run { callback(null); return }

        photoCallback = callback

        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: run {
                val cb = photoCallback; photoCallback = null; cb?.invoke(null)
                return@setOnImageAvailableListener
            }
            image.use {
                val buffer = it.planes[0].buffer
                val bytes = ByteArray(buffer.remaining()).also { b -> buffer.get(b) }
                val cb = photoCallback
                photoCallback = null
                cb?.invoke(bytes)
            }
        }, backgroundHandler)

        val orientation = getJpegOrientation()   // (reads the display: here, not on the camera's thread)
        val shoot: () -> Unit = {
            try {
                val captureRequest = device
                    .createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.JPEG_ORIENTATION, orientation)
                        // The flash fires here ("on" / "auto"); a lit torch stays lit through the frame.
                        flash(device.id)
                        zoom(device.id)
                    }.build()
                session.capture(captureRequest, null, backgroundHandler)
            } catch (e: Exception) {
                photoCallback = null
                callback(null)
            }
        }

        val surface = currentSurface
        val fires = (flashMode == FlashMode.ON || flashMode == FlashMode.AUTO) && surface != null &&
            try { hasFlash(device.id) } catch (e: Exception) { false }
        if (fires && surface != null) meter(session, device, surface, shoot) else shoot()
    }

    /** Record a video of the camera shown. [done] hears null once it records, [BUSY] when a take is
     *  there already, [FAILED] without a running preview or a recorder; on the camera's thread or
     *  this one. The microphone's permission is granted before, when the sound is wanted. */
    fun startRecording(options: VideoOptions?, done: (String?) -> Unit) {
        if (take != null) return done(BUSY)
        val surface = currentSurface
        if (surface == null || captureSession == null || cameraDevice == null || switching.get() != null) return done(FAILED)
        val video = try {
            VideoTake(context, options, captureWidth, captureHeight, getJpegOrientation(), started = { video, records ->
                if (records) done(null)
                else main.post {
                    if (take === video) take = null
                    done(FAILED)
                }
            }, onStop = { video, reason ->
                if (take === video) onCameraThread { if (endSession(video)) ended(video, reason) }
            })
        } catch (e: Exception) {
            return done(FAILED)
        }
        take = video
        // (after a recording still being ended there)
        onCameraThread { startPreview(surface, video) }
    }

    /** Stop and take the video: [done] hears it, or why there is none ([NOT_RECORDING], [FAILED]);
     *  on the camera's thread or this one. */
    fun stopRecording(done: (VideoRecording?, String?) -> Unit) {
        val video = take
        if (video == null || video.state == VideoTake.State.STARTING) return done(null, NOT_RECORDING)
        take = null
        onCameraThread {
            endSession(video)
            val recording = video.video()
            done(recording, if (recording == null) FAILED else null)
        }
    }

    /** Stop and discard, in any state. */
    fun cancelRecording(done: () -> Unit) {
        val video = take ?: return done()
        take = null
        onCameraThread {
            endSession(video)
            video.discard()
            done()
        }
    }

    /** The camera goes: a video it was recording ends here and waits to be taken. Any thread. */
    private fun interruptTake() {
        videoSurface = null
        val video = take ?: return
        if (video.end()) ended(video, RecordingEndReason.INTERRUPTED)
    }

    private fun ended(video: VideoTake, reason: RecordingEndReason) {
        // (stopped by the app meanwhile: it has the video, nothing to say)
        main.post { if (take === video) onRecordingEnded?.invoke(if (video.written) reason else RecordingEndReason.FAILED) }
    }

    /** End [video] and give the session back to the preview: whether it was recording until now. */
    private fun endSession(video: VideoTake): Boolean {
        if (video.state == VideoTake.State.ENDED) return false
        videoSurface = null
        try { captureSession?.stopRepeating() } catch (e: Exception) {}   // (closing already)
        val recorded = video.end()
        currentSurface?.let { startPreview(it) }
        return recorded
    }

    /** What blocks (the recorder's stop, reading the file) runs off the main thread — on the
     *  camera's, or on one of its own when the camera is closed. */
    private fun onCameraThread(work: () -> Unit) {
        if (backgroundHandler?.post(work) != true) Thread(work).start()
    }

    // endregion

    // region Camera open / close

    private fun open(surface: Surface) {
        startBackgroundThread()
        openCamera(surface)
    }

    private fun close() {
        closeCamera()
        stopBackgroundThread()
    }

    private fun openCamera(previewSurface: Surface) {
        val cameraId = getCameraId(facingMode)
            ?: return report("no ${if (facingMode == CameraFacingMode.FRONT) "front" else "back"} camera on this device")
        imageReader = ImageReader.newInstance(captureWidth, captureHeight, ImageFormat.JPEG, 1)
        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    metering = null
                    zoomRange = try { zoomRangeOf(camera.id) } catch (e: Exception) { Range(1f, 1f) }
                    onZoomRange?.invoke(zoomRange)
                    startPreview(previewSurface)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    interruptTake()
                    camera.close(); cameraDevice = null
                    report("the camera was taken by another app")
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    interruptTake()
                    camera.close(); cameraDevice = null
                    report("the camera could not be opened (error $error)")
                }
            }, backgroundHandler)
        } catch (e: SecurityException) {
            // The permission is granted before start(): one revoked since lands here.
            report("The camera permission was denied")
        } catch (e: Exception) {
            report("the camera could not be opened")
        }
    }

    /** The camera could not be opened, or its preview stopped: to the switch that was waiting for
     *  it — the call that asked rejects — else to [onError], on the main thread (the camera's
     *  callbacks run on its own). */
    private fun report(message: String) {
        if (settleSwitch(FAILED)) return
        main.post { if (!didShutdown) onError?.invoke(message) }
    }

    /** Settle the switch in flight, if one is: whether one was. */
    private fun settleSwitch(problem: String?): Boolean {
        val done = switching.getAndSet(null) ?: return false
        done(problem)
        return true
    }

    /** Configure the session: the preview, the photos, and [video] when one is to be recorded. A
     *  camera that cannot feed all three records without [photos] (`takePhoto` fails meanwhile); one
     *  that cannot record at all ends the take and keeps the preview. */
    private fun startPreview(previewSurface: Surface, video: VideoTake? = null, photos: Boolean = true) {
        val device = cameraDevice ?: run { video?.end(); return }
        val reader = imageReader ?: run { video?.end(); return }
        val turn = configuring.incrementAndGet()

        fun refused() {
            if (turn != configuring.get() || cameraDevice !== device) { video?.end(); return }
            if (video == null) return report("the camera preview could not start")
            if (photos) return startPreview(previewSurface, video, photos = false)
            video.end()
            startPreview(previewSurface)
        }

        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (turn != configuring.get()) { video?.end(); return }
                captureSession = session
                videoSurface = video?.surface
                // Built here, not before the session: a flash mode written meanwhile is in it.
                try {
                    session.setRepeatingRequest(previewRequest(previewSurface) ?: return, null, backgroundHandler)
                    settleSwitch(null)   // the camera asked for is the one shown
                } catch (e: Exception) {
                    return refused()
                }
                // Cancelled meanwhile, or the recorder would not start: the preview alone.
                if (video != null && !video.begin()) {
                    videoSurface = null
                    startPreview(previewSurface)
                }
            }
            override fun onConfigureFailed(session: CameraCaptureSession) = refused()
        }
        val targets = listOfNotNull(previewSurface, if (photos) reader.surface else null, video?.surface)
        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(targets, callback, backgroundHandler)
        } catch (e: Exception) {
            refused()
        }
    }

    /** The preview's repeating request, the flash mode in it; null without a camera open. */
    private fun previewRequest(previewSurface: Surface): CaptureRequest? {
        val device = cameraDevice ?: return null
        val video = videoSurface
        return device.createCaptureRequest(if (video == null) CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(previewSurface)
            video?.let { addTarget(it) }
            flash(device.id)
            zoom(device.id)
        }.build()
    }

    /** The flash mode in a request of the camera [cameraId] — nothing on a camera without a flash.
     *  The lamp is the request's own; a flash for a photo is the auto exposure's, which fires it
     *  in a still capture and nowhere else (so the preview's request carries the same mode: the
     *  metering before the shot runs under it). */
    private fun CaptureRequest.Builder.flash(cameraId: String) {
        if (!hasFlash(cameraId)) return
        when (flashMode) {
            FlashMode.TORCH -> set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            FlashMode.ON -> set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
            FlashMode.AUTO -> set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
            FlashMode.OFF -> {}
        }
    }

    /** The zoom in a request of the camera [cameraId]: the system's ratio, which changes the lens of a
     *  camera that has several; before Android 11 the middle of the sensor. */
    private fun CaptureRequest.Builder.zoom(cameraId: String) {
        val ratio = zoomRange.clamp(zoom)
        val of = cameraManager.getCameraCharacteristics(cameraId)
        if (Build.VERSION.SDK_INT >= 30 && of.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
            set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
            return
        }
        val sensor = of.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val w = (sensor.width() / ratio).roundToInt()
        val h = (sensor.height() / ratio).roundToInt()
        val x = (sensor.width() - w) / 2
        val y = (sensor.height() - h) / 2
        set(CaptureRequest.SCALER_CROP_REGION, Rect(x, y, x + w, y + h))
    }

    /** The flash's metering before a photo it may fire in (the AE precapture sequence): the
     *  pre-flash comes, the exposure settles under it, then [shoot] runs — on the camera's thread.
     *  A camera that reports no exposure state, or never enters the sequence, is not waited for. */
    private fun meter(session: CameraCaptureSession, device: CameraDevice, surface: Surface, shoot: () -> Unit) {
        val began = SystemClock.elapsedRealtime()
        val done = AtomicBoolean(false)
        var flashed = false   // the pre-flash was seen (read and written on the camera's thread)
        val watch = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                if (done.get()) return
                val state = result.get(CaptureResult.CONTROL_AE_STATE)
                val waited = SystemClock.elapsedRealtime() - began
                if (state == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) flashed = true
                val settled = state == null ||
                    (flashed && state != CaptureResult.CONTROL_AE_STATE_PRECAPTURE) ||
                    (!flashed && waited > 1000) || waited > 3000
                if (!settled || !done.compareAndSet(false, true)) return
                metering = null
                // (the watch goes: the preview's request again, without a callback)
                try { previewRequest(surface)?.let { s.setRepeatingRequest(it, null, backgroundHandler) } } catch (e: Exception) {}
                shoot()
            }
        }
        try {
            val trigger = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                flash(device.id)
                zoom(device.id)
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            }.build()
            val preview = previewRequest(surface) ?: throw IllegalStateException("no camera")
            metering = watch
            session.setRepeatingRequest(preview, watch, backgroundHandler)
            session.capture(trigger, null, backgroundHandler)
        } catch (e: Exception) {
            metering = null
            if (done.compareAndSet(false, true)) shoot()
        }
    }

    private fun closeCamera() {
        // (the camera draws no more to a recorder about to stop)
        if (videoSurface != null) try { captureSession?.stopRepeating() } catch (e: Exception) {}
        interruptTake()
        captureSession?.close(); captureSession = null
        cameraDevice?.close();   cameraDevice = null
        imageReader?.close();    imageReader = null
    }

    // endregion

    // region Helpers

    /** The camera of that facing: of several the one with the widest view — the camera that spans the
     *  phone's lenses, where the maker shows it to apps — else the first, the main lens. */
    private fun getCameraId(mode: CameraFacingMode): String? {
        val facing = if (mode == CameraFacingMode.FRONT)
            CameraCharacteristics.LENS_FACING_FRONT
        else
            CameraCharacteristics.LENS_FACING_BACK
        return cameraManager.cameraIdList.filter { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == facing
        }.minByOrNull { zoomRangeOf(it).lower }
    }

    /** What the camera can do, 1 = its main lens. Beyond 10 a picture is only pixels. */
    private fun zoomRangeOf(cameraId: String): Range<Float> {
        val of = cameraManager.getCameraCharacteristics(cameraId)
        val range = (if (Build.VERSION.SDK_INT >= 30) of.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null)
            ?: Range(1f, maxOf(1f, of.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f))
        return if (range.upper > 10f && range.lower < 10f) Range(range.lower, 10f) else range
    }

    private fun hasFlash(cameraId: String): Boolean =
        cameraManager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

    @Suppress("DEPRECATION")
    private fun getDisplayRotationDegrees(): Int {
        val rotation = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            display?.rotation
        } else {
            (context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager)
                .defaultDisplay.rotation
        } ?: Surface.ROTATION_0

        return when (rotation) {
            Surface.ROTATION_0   -> 0
            Surface.ROTATION_90  -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else                 -> 0
        }
    }

    private fun getJpegOrientation(): Int {
        val cameraId = getCameraId(facingMode) ?: return 0
        val sensorOrientation = cameraManager.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0

        val displayRotationDegrees = getDisplayRotationDegrees()

        return if (facingMode == CameraFacingMode.FRONT) {
            // Front camera is mirrored, so the display rotation is added
            (sensorOrientation + displayRotationDegrees + 360) % 360
        } else {
            (sensorOrientation - displayRotationDegrees + 360) % 360
        }
    }

    private fun startBackgroundThread() {
        if (backgroundThread != null) return
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try { backgroundThread?.join() } catch (e: InterruptedException) { e.printStackTrace() }
        backgroundThread = null
        backgroundHandler = null
    }

    // endregion

    companion object {
        /** What a setting's call answers instead of null: the camera has no such thing (nothing
         *  changed); it could not be opened. The contract's codes. */
        const val UNAVAILABLE = "unavailable"
        const val FAILED = "failed"
        const val BUSY = "busy"
        const val NOT_RECORDING = "notRecording"

        private val main by lazy { Handler(Looper.getMainLooper()) }
    }
}

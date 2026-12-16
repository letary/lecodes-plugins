//
//  ScreenTake.kt — lecodes-plugins/screen-recorder
//
//  ONE recording: the screen the system lent (MediaProjection), mirrored to a virtual display that
//  draws into an H.264 encoder (MediaCodec), whose output a thread of the take writes to an .mp4
//  (MediaMuxer). Not a MediaRecorder: a display sends a frame per refresh — 120 a second while
//  something moves, at three times the bitrate asked for — and none while the screen stands still,
//  and a MediaRecorder neither drops the first nor counts the time of the second.
//
//  The picture keeps the size it began with: a turned device is fitted into it by the display. Made
//  and called on the main thread, but `end`, which blocks while the file is finished.
//

package io.letary.lecodes.plugins.screenrecorder

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import io.letary.lecodes.services.PluginFile
import java.io.File
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The constructor records, or throws — the projection stopped then. */
internal class ScreenTake(
    context: Context,
    private val projection: MediaProjection,
    options: ScreenRecordOptions?,
    /** The recording wants to stop: its limit, the system, an error. Main thread. */
    private val wantsStop: (ScreenTake, ScreenRecordingEndReason) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val file = File.createTempFile("lecodes-screen-", ".mp4", context.cacheDir)
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    private var writing: Thread? = null
    @Volatile private var over = false

    // The writing thread's, read when it is done (µs; the first frame is 0):
    private var track = -1
    private var first = -1L
    private var last = 0L
    /** When the last frame came, by System.nanoTime. */
    private var lastAt = 0L
    private var seconds = 0.0

    /** The file is whole. */
    @Volatile var written = false
        private set

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = wantsStop(this@ScreenTake, ScreenRecordingEndReason.INTERRUPTED)
    }
    private val limit = Runnable { wantsStop(this, ScreenRecordingEndReason.MAX_DURATION) }

    init {
        try {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
            // 1080 across at most; an encoder takes no odd size.
            val scale = min(1.0, min(1080.0 / min(metrics.widthPixels, metrics.heightPixels), 2400.0 / max(metrics.widthPixels, metrics.heightPixels)))
            val width = (metrics.widthPixels * scale / 2).roundToInt() * 2
            val height = (metrics.heightPixels * scale / 2).roundToInt() * 2

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // (the encoder spends the bitrate per frame: what is over the rate is dropped before it)
                if (Build.VERSION.SDK_INT >= 29) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FPS.toFloat())
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also { this.codec = it }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface().also { this.surface = it }
            val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { this.muxer = it }
            codec.start()
            writing = thread(name = "lecodes-screen-recorder") { write(codec, muxer) }

            // (Android 14 makes no display for a projection nobody listens to)
            projection.registerCallback(callback, main)
            display = projection.createVirtualDisplay(
                "lecodes-screen-recorder", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
            ) ?: throw IllegalStateException("no virtual display")
            main.postDelayed(limit, (options?.maxDuration ?: 60_000.0).coerceAtLeast(1.0).toLong())
        } catch (e: Exception) {
            discard()
            throw e
        }
    }

    /** The encoder's output into the file, until its end of stream. */
    private fun write(codec: MediaCodec, muxer: MediaMuxer) {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val index = codec.dequeueOutputBuffer(info, 100_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                }
                if (index < 0) continue
                // (the codec's config is in the track's format already)
                val frame = info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                if (frame && track >= 0) {
                    if (first < 0) first = info.presentationTimeUs
                    info.presentationTimeUs -= first
                    last = info.presentationTimeUs
                    lastAt = System.nanoTime()
                    muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
                }
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(index, false)
                if (end) return
            }
        } catch (e: Exception) {
            // The encoder or the disk: what is written so far is kept (nobody hears this in `end`).
            main.post { wantsStop(this, ScreenRecordingEndReason.FAILED) }
        }
    }

    /** Whether the app is in front: when it is not the picture stands still — the system already shows
     *  something else (the way to the launcher). Main thread. */
    fun setInFront(inFront: Boolean) {
        if (!over) display?.surface = if (inFront) surface else null
    }

    /** Stop recording and give the screen back; once. Off the main thread. */
    @Synchronized fun end() {
        if (over) return
        over = true
        main.removeCallbacks(limit)
        val now = System.nanoTime()
        try { codec?.signalEndOfInputStream() } catch (e: Exception) {}   // (failed already)
        writing?.join(3000)
        written = try { close(now) } catch (e: Exception) { false }
        projection.unregisterCallback(callback)
        display?.release()
        try { codec?.stop() } catch (e: Exception) {}
        codec?.release()
        surface?.release()
        try { muxer?.release() } catch (e: Exception) {}
        projection.stop()
        if (!written) file.delete()
    }

    /** The file closed: whether there is anything in it. A still screen sends no frames, so the last
     *  one is held until [now]: an empty end-of-stream sample says how long it lasts. */
    private fun close(now: Long): Boolean {
        val muxer = muxer ?: return false
        if (first < 0 || writing?.isAlive == true) return false
        // (the last frame lasts a frame at least)
        val end = last + max(1_000_000L / FPS, (now - lastAt) / 1000)
        if (Build.VERSION.SDK_INT >= 26) {
            val info = MediaCodec.BufferInfo().apply { set(0, 0, end, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
            muxer.writeSampleData(track, ByteBuffer.allocateDirect(0), info)
            seconds = end / 1e6
        } else seconds = last / 1e6
        muxer.stop()
        return true
    }

    /** The video of an ended take, its file gone; null without one, or when it does not fit in memory. */
    fun video(): ScreenRecording? {
        if (!written) return null
        val bytes = try { file.readBytes() } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
        file.delete()
        return bytes?.let { ScreenRecording(PluginFile(it, "screen.mp4"), "video/mp4", seconds) }
    }

    fun discard() {
        end()
        file.delete()
    }

    private companion object {
        const val FPS = 30
    }
}

//
//  ScreenTake.kt — lecodes-plugins/screen-recorder
//
//  ONE recording: the screen the system lent (MediaProjection), mirrored to a virtual display that
//  draws into an H.264 encoder (MediaCodec), whose output a thread of the take writes to an .mp4
//  (MediaMuxer). Not a MediaRecorder: a display sends a frame per refresh — 120 a second while
//  something moves, at three times the bitrate asked for — and none while the screen stands still,
//  and a MediaRecorder neither drops the first nor counts the time of the second.
//
//  The sound (SoundTrack.kt), when it is wanted, is a second track written by a thread of its own.
//  Both tracks have to be in the file before either is written, and both count from the first frame.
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
    private var sound: SoundTrack? = null
    @Volatile private var over = false

    // The file, shared by the threads that write it (its lock):
    private val lock = Object()
    private var tracksMissing = 1
    /** Nothing more can be written: the threads that wait for the other track give up. */
    private var broken = false

    // The writing thread's, read when it is done (µs; the first frame is 0):
    private var track = -1
    /** The first frame's time, by the clock of System.nanoTime. */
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
            if (options?.audio == true && Build.VERSION.SDK_INT >= 29) {
                sound = SoundTrack(projection, this)
                tracksMissing = 2
            }
            codec.start()
            writing = thread(name = "lecodes-screen-recorder") { write(codec, muxer) }

            // (Android 14 makes no display for a projection nobody listens to)
            projection.registerCallback(callback, main)
            display = projection.createVirtualDisplay(
                "lecodes-screen-recorder", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
            ) ?: throw IllegalStateException("no virtual display")
            sound?.start()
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
                    track = addTrack(codec.outputFormat)
                }
                if (index < 0) continue
                // (the codec's config is in the track's format already)
                val frame = info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                if (frame && track >= 0) synchronized(lock) {
                    if (first < 0) { first = info.presentationTimeUs; lock.notifyAll() }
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
            fail()
        }
    }

    /** A track of the file; returns when every track is there and the file is open. Throws when the
     *  recording is over before that. */
    fun addTrack(format: MediaFormat): Int = synchronized(lock) {
        val muxer = muxer ?: throw IllegalStateException("no file")
        val track = muxer.addTrack(format)
        if (--tracksMissing == 0) { muxer.start(); lock.notifyAll() }
        while (tracksMissing > 0) {
            if (broken) throw IllegalStateException("the recording is over")
            lock.wait(100)
        }
        track
    }

    /** A sample of the sound, its time by the clock of System.nanoTime (µs): it waits for the first
     *  frame, and what was heard before that is dropped. */
    fun writeSound(track: Int, data: ByteBuffer, info: MediaCodec.BufferInfo) = synchronized(lock) {
        while (first < 0) {
            if (broken) throw IllegalStateException("the recording is over")
            lock.wait(100)
        }
        info.presentationTimeUs -= first
        if (info.presentationTimeUs >= 0) muxer?.writeSampleData(track, data, info)
    }

    /** An encoder or the disk failed: what is written so far is kept. From a writing thread (nobody
     *  hears it in `end`). */
    fun fail() {
        giveUp()
        main.post { wantsStop(this, ScreenRecordingEndReason.FAILED) }
    }

    private fun giveUp() = synchronized(lock) { broken = true; lock.notifyAll() }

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
        sound?.stop()
        try { codec?.signalEndOfInputStream() } catch (e: Exception) {}   // (failed already)
        writing?.join(3000)
        giveUp()   // (the sound of a recording without a frame waits for one)
        sound?.join(1000)
        if (sound?.isAlive == true) { sound?.cut(); sound?.join(500) }   // (stuck: its tail is lost, not the video)
        written = try { synchronized(lock) { close(now) } } catch (e: Exception) { false }
        projection.unregisterCallback(callback)
        display?.release()
        try { codec?.stop() } catch (e: Exception) {}
        codec?.release()
        sound?.release()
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

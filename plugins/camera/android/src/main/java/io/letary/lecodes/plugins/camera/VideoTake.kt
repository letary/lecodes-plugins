//
//  VideoTake.kt — lecodes-plugins/camera
//
//  ONE recording of a CameraPreview, the twin of VideoTake.swift: a MediaRecorder fed by a surface
//  the camera's session draws to (CameraPreview.kt adds it), from `begin` to the file taken or
//  discarded. The camera may be gone at any time (the preview left the screen, another app took
//  it): `end` keeps what was recorded. Called from the main thread and the camera's, hence the lock.
//

package io.letary.lecodes.plugins.camera

import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import io.letary.lecodes.services.PluginFile
import java.io.File

/** [started] hears, once, whether it records. The constructor throws when the device cannot record so. */
internal class VideoTake(
    context: Context,
    options: VideoOptions?,
    width: Int,
    height: Int,
    orientation: Int,
    private var started: ((VideoTake, Boolean) -> Unit)?,
    /** The recorder wants to stop: its limit, an error. On the main thread; `end` is the caller's. */
    onStop: (VideoTake, RecordingEndReason) -> Unit,
) {
    enum class State { STARTING, RECORDING, ENDED }

    @Volatile var state = State.STARTING
        private set

    /** The file is whole. */
    @Volatile var written = false
        private set

    private val file = File.createTempFile("lecodes-video-", ".mp4", context.cacheDir)
    private val recorder = @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
    private var began = 0L
    private var seconds = 0.0

    /** What the camera draws the video to. */
    val surface: Surface

    init {
        try {
            val sound = options?.audio != false
            if (sound) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            recorder.setVideoSize(width, height)
            recorder.setVideoFrameRate(30)
            recorder.setVideoEncodingBitRate(((options?.bitrate ?: 6.0).coerceIn(0.1, 100.0) * 1_000_000).toInt())
            if (sound) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioSamplingRate(44100)
                recorder.setAudioEncodingBitRate(128_000)
            }
            recorder.setOrientationHint(orientation)
            recorder.setMaxDuration((options?.maxDuration ?: 60_000.0).coerceIn(1.0, Int.MAX_VALUE.toDouble()).toInt())
            recorder.setOutputFile(file.path)
            recorder.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) onStop(this, RecordingEndReason.MAX_DURATION)
            }
            recorder.setOnErrorListener { _, _, _ -> onStop(this, RecordingEndReason.FAILED) }
            recorder.prepare()
            surface = recorder.surface
        } catch (e: Exception) {
            recorder.release()
            file.delete()
            throw e
        }
    }

    /** The session draws to [surface]: record. False when it cannot, or was ended meanwhile. */
    @Synchronized fun begin(): Boolean {
        if (state != State.STARTING) return false
        try { recorder.start() } catch (e: Exception) { end(); return false }
        began = SystemClock.elapsedRealtime()
        state = State.RECORDING
        settle(true)
        return true
    }

    /** Stop the recorder: whether it was recording until now. Blocks while the file is finished. */
    @Synchronized fun end(): Boolean {
        if (state == State.ENDED) return false
        val recorded = state == State.RECORDING
        state = State.ENDED
        if (recorded) {
            seconds = (SystemClock.elapsedRealtime() - began) / 1000.0
            // (throws when not one frame was encoded)
            written = try { recorder.stop(); true } catch (e: RuntimeException) { false }
            if (written) length()?.let { seconds = it }
        }
        recorder.release()
        surface.release()
        if (!written) file.delete()
        settle(false)
        return recorded
    }

    /** Seconds, as the file says: the clock also counts the encoder's start. */
    private fun length(): Double? {
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(file.path)
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toDoubleOrNull()?.div(1000)
        } catch (e: Exception) { null } finally { reader.release() }
    }

    private fun settle(records: Boolean) {
        val done = started
        started = null
        done?.invoke(this, records)
    }

    /** The video of an ended take, its file gone; null without one, or when it does not fit in memory. */
    fun video(): VideoRecording? {
        if (!written) return null
        val bytes = try { file.readBytes() } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
        file.delete()
        return bytes?.let { VideoRecording(PluginFile(it, "video.mp4"), "video/mp4", seconds) }
    }

    fun discard() {
        end()
        file.delete()
    }
}

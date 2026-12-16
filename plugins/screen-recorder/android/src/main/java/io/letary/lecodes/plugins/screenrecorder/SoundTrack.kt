//
//  SoundTrack.kt — lecodes-plugins/screen-recorder
//
//  The app's own sound as a track of a ScreenTake's file: what the app plays (AudioPlaybackCapture,
//  this app's uid alone — the projection would lend the music of another app too), AAC, written by a
//  thread of its own. Never the microphone, though its permission is what the system asks for it.
//
//  The clock: a sample's time is counted from the samples before it, so the sound is even, and
//  anchored to System.nanoTime, which the frames are timed by too: by the record's own timestamp, which
//  knows how long a sample was under way (about 70 ms), else by when it was read. Where the system handed over
//  nothing for a while the count falls behind the clock and is set right.
//

package io.letary.lecodes.plugins.screenrecorder

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Process
import androidx.annotation.RequiresApi
import kotlin.concurrent.thread
import kotlin.math.abs

/** The constructor throws when the sound cannot be had. The microphone permission is granted before. */
@RequiresApi(29)
internal class SoundTrack(projection: MediaProjection, private val take: ScreenTake) {

    private val record: AudioRecord
    private val codec: MediaCodec
    private var writing: Thread? = null
    @Volatile private var over = false
    private val stamp = AudioTimestamp()

    val isAlive: Boolean get() = writing?.isAlive == true

    init {
        val heard = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .addMatchingUid(Process.myUid())
            .build()
        val pcm = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        @SuppressLint("MissingPermission")
        val record = AudioRecord.Builder()
            .setAudioFormat(pcm)
            .setBufferSizeInBytes(RATE * FRAME)   // a second: the file opens with the first frame, the sound waits
            .setAudioPlaybackCaptureConfig(heard)
            .build()
        this.record = record
        codec = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        } catch (e: Exception) {
            record.release()
            throw e
        }
    }

    fun start() {
        codec.start()
        record.startRecording()
        writing = thread(name = "lecodes-screen-sound") {
            try { write() } catch (e: Exception) { if (!over) take.fail() }
        }
    }

    /** No more sound: the thread writes what it has and ends. */
    fun stop() { over = true }

    fun join(ms: Long) { writing?.join(ms) }

    fun release() {
        try { record.stop() } catch (e: Exception) {}
        record.release()
        try { codec.stop() } catch (e: Exception) {}
        codec.release()
    }

    /** No waiting for what the thread still reads. */
    fun cut() { try { record.stop() } catch (e: Exception) {} }

    /** When the sample number [frame] of the record was heard, µs; null while the record cannot say. */
    private fun heardAt(frame: Long): Long? {
        if (record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) return null
        val time = stamp.nanoTime / 1000 + (frame - stamp.framePosition) * 1_000_000L / RATE
        return time.takeIf { abs(System.nanoTime() / 1000 - it) < 2_000_000 }   // (some devices answer nonsense)
    }

    private fun write() {
        val pcm = ByteArray(CHUNK)
        val info = MediaCodec.BufferInfo()
        var track = -1
        var base = -1L     // µs, the clock's time of the first sample
        var stamped = false   // base is of the record's timestamp
        var last = 0L
        var frames = 0L
        var ending = false
        while (true) {
            if (!ending) {
                val n = if (over) 0 else record.read(pcm, 0, CHUNK)
                if (n < 0) throw IllegalStateException("AudioRecord.read: $n")
                val count = n / FRAME
                val known = heardAt(frames)
                val clock = known ?: (System.nanoTime() / 1000 - count * 1_000_000L / RATE)
                val late = clock - (base + frames * 1_000_000L / RATE)
                if (base < 0 || (known != null && !stamped) || late > 100_000) {
                    base = clock - frames * 1_000_000L / RATE
                    stamped = known != null
                }
                val index = codec.dequeueInputBuffer(100_000)
                if (index >= 0) {
                    val time = maxOf(last, base + frames * 1_000_000L / RATE)   // (never back)
                    last = time
                    codec.getInputBuffer(index)!!.apply { clear(); put(pcm, 0, n) }
                    ending = over
                    codec.queueInputBuffer(index, 0, n, time, if (ending) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    frames += count
                }
            }
            while (true) {
                val index = codec.dequeueOutputBuffer(info, if (ending) 100_000 else 0)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = take.addTrack(codec.outputFormat); continue }
                if (index < 0) break
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && track >= 0) {
                    take.writeSound(track, codec.getOutputBuffer(index)!!, info)
                }
                codec.releaseOutputBuffer(index, false)
                if (end) return
            }
        }
    }

    private companion object {
        const val RATE = 44_100
        /** Bytes of one moment: two channels of 16 bits. */
        const val FRAME = 4
        const val CHUNK = 1024 * FRAME
    }
}

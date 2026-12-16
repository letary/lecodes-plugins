//
//  ScreenRecorderService.kt — lecodes-plugins/screen-recorder
//
//  The service's calls (ScreenRecorder.gen.kt, from contract.d.ts), on the main thread. A start is
//  a few steps, each waiting for the one before, as the system demands: the microphone permission when
//  the sound is wanted (the system lends the app's own sound for it), the user's consent (its own
//  dialog, started for a result from a fragment of the host's activity), the foreground service
//  (ScreenCaptureService), the recording (ScreenTake). A consent is good for one recording.
//  A recording ends when the app leaves the screen (and shows nothing new from the moment it is on
//  its way out, the activity paused): the system lends the whole of it, and what comes
//  after — the launcher, another app, the lock screen — is not the app's to film.
//  What blocks — finishing the file, reading it — runs on a thread of its own.
//

package io.letary.lecodes.plugins.screenrecorder

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import io.letary.lecodes.LecodesEngine
import io.letary.lecodes.services.Permissions
import io.letary.lecodes.services.Reply
import io.letary.lecodes.services.resolve
import java.util.concurrent.Executors

internal class ScreenRecorderService(
    private val engine: LecodesEngine,
    private val context: Context,
    private val events: ScreenRecorderEvents,
) : ScreenRecorderPlugin {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

    /** The start under way: what cancel() takes away from under the dialog. */
    private var starting: Any? = null
    /** The recording, or the one that ended and waits for stop(). */
    private var take: ScreenTake? = null
    /** The take that ended on its own: it says so once. */
    private var ended: ScreenTake? = null

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStopped(activity: Activity) {
            if (activity === engine.getActivity() && !activity.isChangingConfigurations) {
                take?.let { stopped(it, ScreenRecordingEndReason.INTERRUPTED) }
            }
        }
        override fun onActivityCreated(activity: Activity, state: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {
            if (activity === engine.getActivity()) take?.setInFront(true)
        }
        override fun onActivityPaused(activity: Activity) {
            if (activity === engine.getActivity()) take?.setInFront(false)
        }
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    init {
        (context as Application).registerActivityLifecycleCallbacks(lifecycle)
    }

    override fun start(options: ScreenRecordOptions?, reply: Reply<Unit, ScreenRecorderCode>) {
        if (starting != null || take != null || ConsentFragment.asking) return reply.reject(ScreenRecorderCode.BUSY)
        val turn = Any()
        starting = turn
        val kinds = if (options?.audio == true && Build.VERSION.SDK_INT >= 29) listOf(Permissions.Kind.MICROPHONE) else emptyList()
        engine.permissions.ensure(kinds) { granted ->
            when {
                starting !== turn -> reply.reject(ScreenRecorderCode.FAILED)   // cancelled under the dialog
                granted -> ask(turn, options, reply)
                else -> { starting = null; reply.reject(ScreenRecorderCode.DENIED) }
            }
        }
    }

    /** The system's dialog, then the service and the recording. */
    private fun ask(turn: Any, options: ScreenRecordOptions?, reply: Reply<Unit, ScreenRecorderCode>) {
        fun fail(code: ScreenRecorderCode) {
            if (starting === turn) starting = null
            reply.reject(code)
        }
        val activity = engine.getActivity() ?: return fail(ScreenRecorderCode.FAILED)
        val fm = activity.supportFragmentManager
        // No fragment is added once the activity saved its state (the app is in the background).
        if (activity.isFinishing || activity.isDestroyed || fm.isStateSaved) return fail(ScreenRecorderCode.FAILED)
        val fragment = fm.findFragmentByTag(ConsentFragment.TAG) as? ConsentFragment
            ?: ConsentFragment().also { fm.beginTransaction().add(it, ConsentFragment.TAG).commitNow() }
        val consent = { result: Int, data: Intent? ->
            when {
                starting !== turn -> reply.reject(ScreenRecorderCode.FAILED)   // cancelled under the dialog
                result != Activity.RESULT_OK || data == null -> fail(ScreenRecorderCode.DENIED)
                else -> ScreenCaptureService.start(context) { ready ->
                    val video = if (!ready || starting !== turn) null else try {
                        manager.getMediaProjection(result, data)?.let { ScreenTake(context, it, options, ::stopped) }
                    } catch (e: Exception) { null }
                    if (video == null) {
                        ScreenCaptureService.stop(context)
                        fail(ScreenRecorderCode.FAILED)
                    } else {
                        starting = null
                        take = video
                        reply.resolve()
                    }
                }
            }
        }
        try { fragment.launch(manager.createScreenCaptureIntent(), consent) } catch (e: Exception) { fail(ScreenRecorderCode.FAILED) }
    }

    /** The recording's own wish: it ends and waits to be taken. */
    private fun stopped(video: ScreenTake, reason: ScreenRecordingEndReason) {
        if (take !== video || ended === video) return
        ended = video
        finish(video) {
            // (stopped by the app meanwhile: it has the video, nothing to say)
            if (take === video) events.ended(if (video.written) reason else ScreenRecordingEndReason.FAILED)
        }
    }

    override fun stop(reply: Reply<ScreenRecording, ScreenRecorderCode>) {
        val video = take ?: return reply.reject(ScreenRecorderCode.NOT_RECORDING)
        take = null
        ended = null
        finish(video)
        io.execute {
            val recording = video.video()
            if (recording != null) reply.resolve(recording) else reply.reject(ScreenRecorderCode.FAILED)
        }
    }

    override fun cancel(reply: Reply<Unit, ScreenRecorderCode>) {
        drop()
        io.execute { reply.resolve() }
    }

    override fun close() {
        (context as Application).unregisterActivityLifecycleCallbacks(lifecycle)
        drop()
        io.shutdown()   // (what is queued still runs)
    }

    private fun drop() {
        starting = null
        val video = take ?: return
        take = null
        ended = null
        finish(video)
        io.execute { video.discard() }
    }

    /** End the take off the main thread, then let the foreground service go — unless a new recording
     *  has it by then. */
    private fun finish(video: ScreenTake, then: () -> Unit = {}) = io.execute {
        video.end()
        main.post {
            if (starting == null && (take == null || take === video)) ScreenCaptureService.stop(context)
            then()
        }
    }
}

/**
 * The fragment the system's dialog is started from (the activity result contract needs one). The
 * callback is the CLASS's, not the instance's: the activity made again under the dialog (a turn of
 * the device) brings a new instance, and the result still finds who waits for it.
 */
class ConsentFragment : Fragment() {

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val done = pending
        pending = null
        done?.invoke(result.resultCode, result.data)
    }

    fun launch(intent: Intent, callback: (Int, Intent?) -> Unit) {
        pending = callback
        try { launcher.launch(intent) } catch (e: Exception) { pending = null; throw e }
    }

    companion object {
        const val TAG = "LecodesScreenRecorderConsent"
        private var pending: ((Int, Intent?) -> Unit)? = null

        /** The dialog is up. */
        val asking: Boolean get() = pending != null
    }
}

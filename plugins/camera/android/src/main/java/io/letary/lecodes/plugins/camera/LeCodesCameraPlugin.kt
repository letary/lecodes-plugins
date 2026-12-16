//
//  LeCodesCameraPlugin.kt — lecodes-plugins/camera
//
//  The plugin's two surfaces, one camera preview class under both (CameraPreview.kt) — the Kotlin
//  twin of CameraPlugin.swift:
//   - the VIEW "camera" (CameraViewInstance): the fullscreen preview the app pushes or opens; its
//     params are read once, at creation, and its view is the preview itself;
//   - the HOST NODE "camera" (CameraNodeInstance): the preview as a box of a screen's layout, laid
//     out and painted by the core's holder (UINodeHost); its props `facingMode` and `flashMode` are LIVE.
//  WHEN and WITH WHAT to show either is app (TS) code. The channels are the contract's
//  (../contract.d.ts): CameraViewPlugin.gen.kt is generated from it (one file for both surfaces).
//
//  The camera permission (CameraPlugin.swift's rules):
//   - the View's is asked by the SDK's wrapper BEFORE the View is presented, so the View starts at
//     once;
//   - the node's is asked HERE, through the engine's permissions (the SDK's same service): a node is
//     no destination, nothing presents it. The camera opens a main-looper turn after the instance is
//     made — the node's first commit hands its props over right after the `kind` write that made it,
//     so the camera opened is the one `facingMode` says — once the permission is granted; denied (or
//     no activity to ask on), the node sends `error` and stays an empty preview.
//  The microphone's is asked by both when a recording with sound starts.
//

package io.letary.lecodes.plugins.camera

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import io.letary.lecodes.LecodesEngine
import io.letary.lecodes.services.Permissions
import io.letary.lecodes.services.PluginCode
import io.letary.lecodes.services.PluginFile
import io.letary.lecodes.services.Reply
import io.letary.lecodes.services.resolve

object LeCodesCameraPlugin {

    const val PLUGIN_ID = "camera"

    fun register(engine: LecodesEngine, context: Context) {
        val appContext = context.applicationContext
        CameraViewChannel.register(engine) { params, events -> CameraViewInstance(appContext, engine.permissions, params, events) }
        UICameraNodeGlue.register(engine) { events -> CameraNodeInstance(appContext, engine.permissions, events) }
    }
}

/** A setting's call of both surfaces, settled by what the preview answered (CameraPreview's
 *  UNAVAILABLE / FAILED, null when the camera has it). */
private fun <C : PluginCode> Reply<Unit, C>.settle(problem: String?, unavailable: C, failed: C, busy: C = failed) = when (problem) {
    null -> resolve()
    CameraPreview.UNAVAILABLE -> reject(unavailable)
    CameraPreview.BUSY -> reject(busy)
    else -> reject(failed)
}

/** `takePhoto` of both surfaces: the frame as a JPEG File, [failed] without one. */
private fun <C : PluginCode> CameraPreview.takePhoto(reply: Reply<PluginFile, C>, failed: C) {
    takePhoto { bytes ->
        if (bytes == null) reply.reject(failed)
        else reply.resolve(PluginFile(bytes, "image.jpg"))
    }
}

/** `startRecording` of both surfaces: the microphone asked for first, when the sound is wanted. */
private fun <C : PluginCode> CameraPreview.startRecording(
    options: VideoOptions?, permissions: Permissions, reply: Reply<Unit, C>, busy: C, denied: C, failed: C,
) {
    val kinds = if (options?.audio == false) emptyList() else listOf(Permissions.Kind.MICROPHONE)
    permissions.ensure(kinds) { granted ->
        if (!granted) reply.reject(denied)
        else startRecording(options) { problem -> reply.settle(problem, failed, failed, busy) }
    }
}

/** `stopRecording` of both surfaces. */
private fun <C : PluginCode> CameraPreview.stopRecording(reply: Reply<VideoRecording, C>, notRecording: C, failed: C) =
    stopRecording { video, problem ->
        if (video != null) reply.resolve(video)
        else reply.reject(if (problem == CameraPreview.NOT_RECORDING) notRecording else failed)
    }

// ---- the View ---------------------------------------------------------------------------------

/** The view "camera": a CameraPreview started at once, on the camera of the View's params. */
internal class CameraViewInstance(
    context: Context,
    private val permissions: Permissions,
    params: CameraParams,
    events: CameraViewEvents,
) : CameraViewPlugin {
    private val preview = CameraPreview(context, params.facingMode.mode(), params.flashMode ?: FlashMode.OFF).also {
        it.onError = { message -> events.error(message) }
        it.onZoomRange = { range -> events.zoomRange(range.lower.toDouble(), range.upper.toDouble()) }
        it.onRecordingEnded = { reason -> events.recordingEnded(reason) }
        it.setFirstZoom(params.zoom ?: 1.0)
        it.start()
    }

    override val view: View get() = preview

    override fun takePhoto(reply: Reply<PluginFile, CameraViewCode>) = preview.takePhoto(reply, CameraViewCode.FAILED)

    override fun setFacingMode(mode: Facing, reply: Reply<Unit, CameraViewCode>) =
        preview.cameraSetFacingMode(mode.mode()) { reply.settle(it, CameraViewCode.UNAVAILABLE, CameraViewCode.FAILED, CameraViewCode.BUSY) }

    override fun setFlashMode(mode: FlashMode, reply: Reply<Unit, CameraViewCode>) =
        reply.settle(preview.cameraSetFlashMode(mode, strict = true), CameraViewCode.UNAVAILABLE, CameraViewCode.FAILED)

    override fun setZoom(zoom: Double, reply: Reply<Unit, CameraViewCode>) {
        preview.cameraSetZoom(zoom)
        reply.resolve()
    }

    override fun startRecording(options: VideoOptions?, reply: Reply<Unit, CameraViewCode>) =
        preview.startRecording(options, permissions, reply, CameraViewCode.BUSY, CameraViewCode.DENIED, CameraViewCode.FAILED)

    override fun stopRecording(reply: Reply<VideoRecording, CameraViewCode>) =
        preview.stopRecording(reply, CameraViewCode.NOT_RECORDING, CameraViewCode.FAILED)

    override fun cancelRecording(reply: Reply<Unit, CameraViewCode>) = preview.cancelRecording { reply.resolve() }

    override fun destroy() = preview.shutdown()
}

// ---- the host node ----------------------------------------------------------------------------

/** The host node "camera": a CameraPreview as the node's box, opened after the first commit and the
 *  permission (the header's rules). */
internal class CameraNodeInstance(
    context: Context,
    private val permissions: Permissions,
    private val events: UICameraNodeEvents,
) : UICameraNodeInstance {
    private val preview = CameraPreview(context).also {
        it.onError = { message -> events.error(message) }
        it.onZoomRange = { range -> events.zoomRange(range.lower.toDouble(), range.upper.toDouble()) }
        it.onRecordingEnded = { reason -> events.recordingEnded(reason) }
    }
    private var destroyed = false

    override val view: View get() = preview

    init {
        main.post { askThenStart() }
    }

    private fun askThenStart() {
        if (destroyed) return
        permissions.request(Permissions.Kind.CAMERA, onError = { message -> if (!destroyed) events.error(message) }) { state ->
            if (destroyed) return@request
            if (state == Permissions.State.GRANTED) preview.start()
            else events.error("The camera permission was denied")
        }
    }

    // The props are what the camera starts with (and what the wrapper writes after a call went
    // through — the camera has it already, nothing happens); a later write still acts, unanswered.
    override fun setFacingMode(value: Facing?) = preview.cameraSetFacingMode(value.mode())

    /** What the camera starts with, and only that: the wrapper writes it back after every `setZoom`,
     *  and under a pinch that write would undo the calls made since. */
    override fun setZoom(value: Double?) = preview.setFirstZoom(value ?: 1.0)

    override fun setFlashMode(value: FlashMode?) { preview.cameraSetFlashMode(value ?: FlashMode.OFF) }

    override fun takePhoto(reply: Reply<PluginFile, UICameraNodeCode>) = preview.takePhoto(reply, UICameraNodeCode.FAILED)

    override fun setFacingMode(mode: Facing, reply: Reply<Unit, UICameraNodeCode>) =
        preview.cameraSetFacingMode(mode.mode()) { reply.settle(it, UICameraNodeCode.UNAVAILABLE, UICameraNodeCode.FAILED, UICameraNodeCode.BUSY) }

    override fun setFlashMode(mode: FlashMode, reply: Reply<Unit, UICameraNodeCode>) =
        reply.settle(preview.cameraSetFlashMode(mode, strict = true), UICameraNodeCode.UNAVAILABLE, UICameraNodeCode.FAILED)

    override fun setZoom(zoom: Double, reply: Reply<Unit, UICameraNodeCode>) {
        preview.cameraSetZoom(zoom)
        reply.resolve()
    }

    override fun startRecording(options: VideoOptions?, reply: Reply<Unit, UICameraNodeCode>) =
        preview.startRecording(options, permissions, reply, UICameraNodeCode.BUSY, UICameraNodeCode.DENIED, UICameraNodeCode.FAILED)

    override fun stopRecording(reply: Reply<VideoRecording, UICameraNodeCode>) =
        preview.stopRecording(reply, UICameraNodeCode.NOT_RECORDING, UICameraNodeCode.FAILED)

    override fun cancelRecording(reply: Reply<Unit, UICameraNodeCode>) = preview.cancelRecording { reply.resolve() }

    /** The node released: the camera closes for good. */
    override fun destroy() {
        destroyed = true
        preview.shutdown()
    }

    private companion object {
        val main by lazy { Handler(Looper.getMainLooper()) }
    }
}

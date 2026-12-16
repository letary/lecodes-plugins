//
//  CameraPlugin.swift — lecodes-plugins/camera
//
//  The plugin's two surfaces, one camera preview class under both (CameraPreview.swift):
//   - the VIEW "camera" (CameraViewInstance): the fullscreen preview the app pushes or opens; its
//     params are read once, at creation, and its view is the preview itself;
//   - the HOST NODE "camera" (CameraNodeInstance): the preview as a box of a screen's layout, laid
//     out and painted by the core's holder (UINodeHost); its props `facingMode` and `flashMode` are LIVE.
//  WHEN and WITH WHAT to show either is the app's code; the calls, their arguments, the File a photo
//  crosses as and the events are CameraViewPlugin.gen.swift, generated from contract.d.ts (one file
//  for both surfaces: the contract's types once, the View's channel, the node's glue).
//
//  The camera permission:
//   - the View's is asked by the SDK's wrapper BEFORE the View is presented (`prepareCamera`: the
//     current destination stays on screen while the dialog is up), so the View starts at once;
//   - the node's is asked HERE, through the engine's permissions (the SDK's same service): a node is
//     no destination, nothing presents it. The session starts a main-queue turn after the instance
//     is made — the node's first commit hands its props over right after the `kind` write that made
//     it, so the camera attached is the one `facingMode` says — once the permission is granted;
//     denied, the node sends `error` and stays an empty preview.
//  The microphone's is asked by both when a recording with sound starts.
//

import UIKit
import LeCodes

public enum LeCodesCameraPlugin {

    public static let pluginId = "camera"

    public static func register(in engine: LeCodesEngine) {
        CameraViewChannel.register(in: engine) { [permissions = engine.permissions] params, events in
            CameraViewInstance(permissions, params, events)
        }
        UICameraNodeGlue.register(in: engine) { [permissions = engine.permissions] events in
            CameraNodeInstance(permissions, events)
        }
    }
}

// MARK: - The View

/// The view "camera": a CameraPreview started at once, on the camera of the View's params.
final class CameraViewInstance: CameraViewPlugin {

    private let preview: CameraPreview
    private let permissions: Permissions

    var view: UIView { preview }

    init(_ permissions: Permissions, _ params: CameraParams, _ events: CameraViewEvents) {
        self.permissions = permissions
        preview = CameraPreview(facingMode: params.facingMode.mode, flashMode: params.flashMode ?? .off)
        preview.onError = { message in events.error(message: message) }
        preview.onZoomRange = { range in events.zoomRange(min: range.lowerBound, max: range.upperBound) }
        preview.onRecordingEnded = { reason in events.recordingEnded(reason: reason) }
        preview.setFirstZoom(params.zoom ?? 1)
        preview.start()
    }

    func takePhoto(_ reply: Reply<PluginFile, CameraViewCode>) { preview.takePhoto(reply) }

    func setFacingMode(_ mode: Facing, _ reply: Reply<Void, CameraViewCode>) {
        preview.setFacingMode(Optional(mode).mode, reply)
    }

    func setFlashMode(_ mode: FlashMode, _ reply: Reply<Void, CameraViewCode>) { preview.setFlashMode(mode, reply) }

    func setZoom(_ zoom: Double, _ reply: Reply<Void, CameraViewCode>) { preview.setZoom(zoom) { reply.resolve() } }

    func startRecording(_ options: VideoOptions?, _ reply: Reply<Void, CameraViewCode>) { preview.startRecording(options, permissions, reply) }

    func stopRecording(_ reply: Reply<VideoRecording, CameraViewCode>) { preview.stopRecording(reply) }

    func cancelRecording(_ reply: Reply<Void, CameraViewCode>) { preview.cancelRecording(reply) }

    /// The world swap drops this instance on the MAIN thread — hand the capture session to its
    /// serial queue first, so the session never deallocates on main mid-stop (the freeze of the QR
    /// scanner: seconds of queued touches right as the next project boots).
    func destroy() { preview.shutdown() }
}

// MARK: - The host node

/// The host node "camera": a CameraPreview as the node's box, started after the first commit and
/// the permission (the header's rules).
final class CameraNodeInstance: UICameraNodeInstance {

    private let preview = CameraPreview()
    private let permissions: Permissions
    private let events: UICameraNodeEvents
    private var destroyed = false

    var view: UIView { preview }

    init(_ permissions: Permissions, _ events: UICameraNodeEvents) {
        self.permissions = permissions
        self.events = events
        preview.onError = { message in events.error(message: message) }
        preview.onZoomRange = { range in events.zoomRange(min: range.lowerBound, max: range.upperBound) }
        preview.onRecordingEnded = { reason in events.recordingEnded(reason: reason) }
        DispatchQueue.main.async { [weak self] in self?.askThenStart() }
    }

    private func askThenStart() {
        guard !destroyed else { return }
        permissions.request(.camera) { [weak self] state in
            guard let self, !self.destroyed else { return }
            guard state == .granted else { return self.events.error(message: "The camera permission was denied") }
            self.preview.start()
        }
    }

    // The props are what the camera starts with (and what the wrapper writes after a call went
    // through — the camera has it already, nothing happens); a later write still acts, unanswered.
    func set(facingMode: Facing?) { preview.setFacingMode(facingMode.mode) }

    /// What the camera starts with, and only that: the wrapper writes it back after every `setZoom`,
    /// and under a pinch that write would undo the calls made since.
    func set(zoom: Double?) { preview.setFirstZoom(zoom ?? 1) }

    /// A write sets the flash (before the start: the session starts with it).
    func set(flashMode: FlashMode?) { preview.setFlashMode(flashMode ?? .off) }

    func takePhoto(_ reply: Reply<PluginFile, UICameraNodeCode>) { preview.takePhoto(reply) }

    func setFacingMode(_ mode: Facing, _ reply: Reply<Void, UICameraNodeCode>) {
        preview.setFacingMode(Optional(mode).mode, reply)
    }

    func setFlashMode(_ mode: FlashMode, _ reply: Reply<Void, UICameraNodeCode>) { preview.setFlashMode(mode, reply) }

    func setZoom(_ zoom: Double, _ reply: Reply<Void, UICameraNodeCode>) { preview.setZoom(zoom) { reply.resolve() } }

    func startRecording(_ options: VideoOptions?, _ reply: Reply<Void, UICameraNodeCode>) { preview.startRecording(options, permissions, reply) }

    func stopRecording(_ reply: Reply<VideoRecording, UICameraNodeCode>) { preview.stopRecording(reply) }

    func cancelRecording(_ reply: Reply<Void, UICameraNodeCode>) { preview.cancelRecording(reply) }

    /// The node released: the session stops and goes, on its queue (CameraViewInstance.destroy).
    func destroy() {
        destroyed = true
        preview.shutdown()
    }
}

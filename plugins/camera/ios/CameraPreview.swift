//
//  CameraPreview.swift — lecodes-plugins/camera
//
//  The ONE camera preview behind both surfaces of the plugin (contract.d.ts): the fullscreen view
//  "camera" (CameraViewInstance) and the host node "camera" (CameraNodeInstance, a box of a screen's
//  layout) each wrap a CameraPreview — the capture session, the preview layer (aspect-fill, clipped
//  to the view), the facing switch, the still capture, the flash (the contract's `flashMode`, a
//  setting kept across a switch: fired for a photo by its capture settings — "on" / "auto" — or lit
//  as a lamp — "torch", the torch of the session's own camera — wherever the camera shown has it). The surfaces differ only in WHEN the session
//  starts (CameraPlugin.swift says why): `start()` once, and from then on the session runs while the
//  view is in a window.
//
//  Threading: ALL AVCaptureSession work (configuration, startRunning, stopRunning,
//  facing-mode swaps, captures, teardown) happens on one serial `sessionQueue` — the same
//  contract as QRScannerView. AVFoundation blocks the calling thread for hardware
//  arbitration, so session setup or dealloc on the main thread freezes the UI for
//  seconds (touches queue up and replay when the camera stack settles). The shutdown
//  block captures the session strongly, so a world swap dropping the last reference
//  on the main thread never deallocates a running session there. The serial queue
//  also keeps start/stop/reconfigure/capture from racing each other: a capture asked
//  right after `start()` runs after the camera was attached.
//

import UIKit
import AVFoundation
import LeCodes

enum CameraFacingMode {
    case front
    case back

    var position: AVCaptureDevice.Position { self == .front ? .front : .back }
}

extension Optional where Wrapped == Facing {
    /// The contract's facing mode (absent = the back camera) as the preview's.
    var mode: CameraFacingMode { self == .front ? .front : .back }
}

/// The codes the camera's calls reject with — the contract's CameraMethods, the same for both
/// surfaces: each surface's generated enum has them as cases.
protocol CameraCode: PluginCode {
    static var failed: Self { get }
    static var unavailable: Self { get }
    static var busy: Self { get }
    static var denied: Self { get }
    static var notRecording: Self { get }
}

/// Why a camera is not the one shown: the device has none of that facing (nothing changed), or it
/// could not be opened — with the words `error` says it in.
enum CameraProblem {
    case unavailable(String)
    case failed(String)

    var message: String {
        switch self { case .unavailable(let message), .failed(let message): return message }
    }
}
extension CameraViewCode: CameraCode {}
extension UICameraNodeCode: CameraCode {}

final class CameraPreview: UIView {

    // MARK: - Private

    private static let sessionQueue = DispatchQueue(label: "lecodes.camera.session", qos: .userInitiated)

    private let session = AVCaptureSession()
    private let photoOutput = AVCapturePhotoOutput()
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var facingMode: CameraFacingMode
    /// What the flash is set to do: it does, wherever the camera shown has the mode.
    private var flashMode: FlashMode
    /// The lamp is wanted lit. Each block of the session queue takes the value of the moment it is
    /// queued, so the last one queued leaves the last value written.
    private var torch: Bool { flashMode == .torch }
    /// `start()` ran: the camera is (being) attached, and the session runs while in a window.
    private var started = false
    private var didShutdown = false

    /// The zoom asked for, 1 = the main lens; a camera shows the nearest it can.
    private var zoom = 1.0

    /// The video being recorded, or recorded and not taken yet (VideoTake.swift). Main thread.
    private var take: VideoTake?

    /// The preview could not start or stopped, as the app reads it (the contract's `error`). Main thread.
    var onError: ((String) -> Void)?
    /// The zoom the camera just attached can do (the contract's `zoomRange`). On the session queue,
    /// before the switch that attached it is answered.
    var onZoomRange: ((ClosedRange<Double>) -> Void)?
    /// The recording stopped on its own (the contract's `recordingEnded`). Main thread.
    var onRecordingEnded: ((RecordingEndReason) -> Void)?

    // MARK: - Init

    init(facingMode: CameraFacingMode = .back, flashMode: FlashMode = .off) {
        self.facingMode = facingMode
        self.flashMode = flashMode
        super.init(frame: .zero)
        // Aspect-fill overflows the layer: the preview never leaves the view's box.
        clipsToBounds = true
        // The preview layer is cheap and main-thread-bound; attach it now so layout
        // works immediately. It shows frames once the session starts on the queue.
        let preview = AVCaptureVideoPreviewLayer(session: session)
        preview.videoGravity = .resizeAspectFill
        // Bottom of the stack: overlays mount as subviews (their layers are sublayers
        // here), and the preview must never cover them regardless of mount timing.
        layer.insertSublayer(preview, at: 0)
        previewLayer = preview
    }

    required init?(coder: NSCoder) { return nil }

    deinit {
        // Last-resort teardown for a release without window removal (world swap drops
        // the plugin instance directly). The block keeps the session AND preview layer
        // alive until the stop completes, so both dealloc on the session queue — never
        // on main (preview-layer dealloc syncs with the capture pipeline; a collision
        // with an in-flight stop was measured blocking main for 9s in the QR twin).
        take?.discard()
        Self.stop(session, releasing: previewLayer)
    }

    // MARK: - Layout

    override func layoutSubviews() {
        super.layoutSubviews()
        previewLayer?.frame = bounds
    }

    // MARK: - Lifecycle

    /// Attach the camera of the facing mode written last and run the session while the view is in
    /// a window. Once; nothing after `shutdown()`.
    func start() {
        guard !started, !didShutdown else { return }
        started = true
        attach(facingMode.position)
        if window != nil { run() }
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil {
            guard started, !didShutdown else { return }
            run()
        } else {
            Self.stop(session)
        }
    }

    /// Explicit teardown (the instance's destroy). Idempotent; safe from the main thread — the
    /// stop, the session's dealloc, AND the preview layer's dealloc all happen on the
    /// session queue (both objects hold connections into the capture pipeline).
    func shutdown() {
        didShutdown = true
        onError = nil
        onRecordingEnded = nil
        take?.discard()
        take = nil
        let preview = previewLayer
        preview?.removeFromSuperlayer()      // pure layer-tree detach — cheap on main
        previewLayer = nil
        Self.stop(session, releasing: preview)
    }

    private func run() {
        Self.sessionQueue.async { [session, torch, zoom] in
            if !session.isRunning { session.startRunning() }
            // A session that starts puts its camera's torch out: lit again here.
            Self.light(torch, session)
            Self.magnify(zoom, session)
        }
    }

    /// The camera at `position`: the one that spans the phone's lenses where there is one — the
    /// system then changes the lens by the zoom, the light and the distance — else the main lens.
    private static func camera(_ position: AVCaptureDevice.Position) -> AVCaptureDevice? {
        let types: [AVCaptureDevice.DeviceType] = [.builtInTripleCamera, .builtInDualWideCamera, .builtInDualCamera, .builtInWideAngleCamera]
        return types.lazy.compactMap { AVCaptureDevice.default($0, for: .video, position: position) }.first
    }

    /// The device's zoom factor at which the main lens shows: a device counts from its widest lens,
    /// and where that is the ultra-wide the main one comes in at the first switch-over.
    private static func mainLens(_ device: AVCaptureDevice) -> Double {
        guard device.constituentDevices.first?.deviceType == .builtInUltraWideCamera,
              let factor = device.virtualDeviceSwitchOverVideoZoomFactors.first else { return 1 }
        return factor.doubleValue
    }

    /// What the device can do, 1 = the main lens. Beyond 10 a picture is only pixels.
    private static func zoomRange(_ device: AVCaptureDevice) -> ClosedRange<Double> {
        let main = mainLens(device)
        let min = Double(device.minAvailableVideoZoomFactor) / main
        return min...max(min, Swift.min(Double(device.maxAvailableVideoZoomFactor) / main, 10))
    }

    /// On the session queue: the session's camera at `zoom`, or the nearest it can.
    private static func magnify(_ zoom: Double, _ session: AVCaptureSession) {
        guard let device = device(session), (try? device.lockForConfiguration()) != nil else { return }
        let range = zoomRange(device)
        device.videoZoomFactor = CGFloat(min(max(zoom, range.lowerBound), range.upperBound) * mainLens(device))
        device.unlockForConfiguration()
    }

    /// The session's camera (its other input is a recording's microphone).
    private static func device(_ session: AVCaptureSession) -> AVCaptureDevice? {
        session.inputs.lazy.compactMap { ($0 as? AVCaptureDeviceInput)?.device }.first { $0.hasMediaType(.video) }
    }

    /// On the session queue: the torch of the session's camera lit or put out — where it has one,
    /// and the system lets it be lit (not while the LED is too hot).
    private static func light(_ on: Bool, _ session: AVCaptureSession) {
        guard let device = device(session), device.hasTorch else { return }
        let mode: AVCaptureDevice.TorchMode = on ? .on : .off
        guard device.torchMode != mode, !on || device.isTorchAvailable else { return }
        guard (try? device.lockForConfiguration()) != nil else { return }
        device.torchMode = mode
        device.unlockForConfiguration()
    }

    private static func stop(_ session: AVCaptureSession, releasing preview: AVCaptureVideoPreviewLayer? = nil) {
        sessionQueue.async {
            // The torch is the preview's: it goes out with it (the setting stays, for the next run).
            light(false, session)
            if session.isRunning { session.stopRunning() }
            preview?.session = nil
            // The block's strong captures release the session and the preview layer
            // here, on the session queue.
        }
    }

    /// The session's input becomes the camera at `position` (and the photo output is there). The
    /// outcome goes to `done`, on the session queue; without one, a problem goes to `onError` on
    /// the main thread.
    private func attach(_ position: AVCaptureDevice.Position, then done: ((CameraProblem?) -> Void)? = nil) {
        Self.sessionQueue.async { [session, photoOutput, torch, zoom, onZoomRange, weak self] in
            // The camera that leaves the session goes dark; the one shown after is lit if it can be.
            Self.light(false, session)
            // Device lookup + input creation negotiate with the camera hardware — the
            // parts that block for hundreds of ms and must stay off the main thread.
            let problem = Self.attach(position, to: session, photoOutput)
            Self.magnify(zoom, session)
            if session.isRunning { Self.light(torch, session) }
            if problem == nil, let device = Self.device(session) { onZoomRange?(Self.zoomRange(device)) }
            if let done { return done(problem) }
            if let problem { DispatchQueue.main.async { self?.onError?(problem.message) } }
        }
    }

    /// On the session queue: what went wrong, nil when the camera is attached. A camera the device
    /// lacks, or one that cannot be opened, leaves the session's input as it was.
    private static func attach(_ position: AVCaptureDevice.Position, to session: AVCaptureSession, _ output: AVCapturePhotoOutput) -> CameraProblem? {
        guard let device = camera(position) else {
            return .unavailable("no \(position == .front ? "front" : "back") camera on this device")
        }
        guard let input = try? AVCaptureDeviceInput(device: device) else {
            return .failed("the camera could not be opened")
        }
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        let before = session.inputs
        before.forEach { session.removeInput($0) }
        guard session.canAddInput(input) else {
            before.forEach { if session.canAddInput($0) { session.addInput($0) } }
            return .failed("the camera could not be opened")
        }
        session.addInput(input)
        if !session.outputs.contains(output) {
            guard session.canAddOutput(output) else { return .failed("the camera cannot take photos") }
            session.addOutput(output)
        }
        return nil
    }

    // MARK: - Public

    /// Switch the camera. `done` hears nil once the camera asked for is the session's (before
    /// `start()`: once the device is known to have it — `start()` attaches it), else why not, the
    /// facing back to what it was; on the session queue or this one. Without `done` (the node's
    /// prop) a problem goes to `onError`.
    func setFacingMode(_ mode: CameraFacingMode, then done: ((CameraProblem?) -> Void)? = nil) {
        let before = facingMode
        guard before != mode else { done?(nil); return }
        facingMode = mode
        let settle: (CameraProblem?) -> Void = { [weak self] problem in
            if let problem {
                DispatchQueue.main.async {
                    guard let self else { return }
                    if self.facingMode == mode { self.facingMode = before }
                    if done == nil { self.onError?(problem.message) }
                }
            }
            done?(problem)
        }
        guard started, !didShutdown else {
            let position = mode.position
            Self.sessionQueue.async {
                let there = Self.camera(position) != nil
                settle(there ? nil : .unavailable("no \(position == .front ? "front" : "back") camera on this device"))
            }
            return
        }
        attach(mode.position, then: settle)
    }

    /// `setFacingMode` of both surfaces.
    func setFacingMode<C: CameraCode>(_ mode: CameraFacingMode, _ reply: Reply<Void, C>) {
        // (the video recorded is of one camera; one recorded already does not hold it)
        guard mode == facingMode || take == nil || take?.ended == true else { return reply.reject(.busy) }
        setFacingMode(mode) { problem in
            switch problem {
            case nil: reply.resolve()
            case .unavailable: reply.reject(.unavailable)
            case .failed: reply.reject(.failed)
            }
        }
    }

    /// Set what the flash does. The lamp follows at once while the session runs; before `start()`,
    /// off screen and on a camera without the mode it is only kept — for the camera that has it,
    /// the next time the session runs. A flash for a photo is read by `takePhoto`.
    func setFlashMode(_ mode: FlashMode) {
        guard flashMode != mode else { return }
        let lit = torch
        flashMode = mode
        guard torch != lit, started, !didShutdown, window != nil else { return }
        Self.sessionQueue.async { [session, torch] in
            if session.isRunning { Self.light(torch, session) }
        }
    }

    /// `setFlashMode` of both surfaces: `unavailable` — nothing changed — when the camera shown
    /// (the one of the facing mode written last) has no such mode. The lookup talks to the
    /// hardware: on the session queue.
    func setFlashMode<C: CameraCode>(_ mode: FlashMode, _ reply: Reply<Void, C>) {
        guard mode != .off, mode != flashMode else {
            setFlashMode(mode)
            return reply.resolve()
        }
        let position = facingMode.position
        Self.sessionQueue.async { [weak self] in
            let device = Self.camera(position)
            let there = mode == .torch ? device?.hasTorch == true : device?.hasFlash == true
            guard there else { return reply.reject(.unavailable) }
            DispatchQueue.main.async {
                self?.setFlashMode(mode)
                reply.resolve()
            }
        }
    }

    /// `setZoom` of both surfaces: the zoom asked for; a camera shows the nearest it can.
    func setZoom(_ zoom: Double, then done: @escaping () -> Void = {}) {
        self.zoom = zoom
        Self.sessionQueue.async { [session] in
            Self.magnify(zoom, session)
            done()
        }
    }

    /// The zoom to start with: nothing once started.
    func setFirstZoom(_ zoom: Double) {
        if !started { self.zoom = zoom }
    }

    /// The current frame, or nil when there is none to give (not started, no camera, stopped).
    /// Completes on a capture queue.
    func takePhoto(completion: @escaping (UIImage?) -> Void) {
        let flash: AVCaptureDevice.FlashMode = flashMode == .on ? .on : flashMode == .auto ? .auto : .off
        Self.sessionQueue.async { [photoOutput] in
            // A capture without a live video connection raises (an ObjC exception, not catchable).
            guard let connection = photoOutput.connection(with: .video), connection.isEnabled, connection.isActive else {
                return completion(nil)
            }
            let settings = AVCapturePhotoSettings(format: [AVVideoCodecKey: AVVideoCodecType.jpeg])
            // (a mode the camera attached lacks raises too: asked only where it is supported)
            if flash != .off, photoOutput.supportedFlashModes.contains(flash) { settings.flashMode = flash }
            photoOutput.capturePhoto(with: settings, delegate: PhotoCapture(completion))
        }
    }

    /// `takePhoto` of both surfaces: the frame as a JPEG File, `failed` without one.
    func takePhoto<C: CameraCode>(_ reply: Reply<PluginFile, C>) {
        takePhoto { image in
            guard let image, let jpg = image.jpegData(compressionQuality: 0.95) else { return reply.reject(.failed) }
            reply.resolve(PluginFile(data: jpg, name: "image.jpg"))
        }
    }

    // MARK: - Video

    /// `startRecording` of both surfaces: the microphone asked for first, when the sound is wanted.
    func startRecording<C: CameraCode>(_ options: VideoOptions?, _ permissions: Permissions, _ reply: Reply<Void, C>) {
        guard take == nil else { return reply.reject(.busy) }
        permissions.ensure(options?.audio == false ? [] : [.microphone]) { [weak self] granted in
            guard granted else { return reply.reject(.denied) }
            guard let self, self.started, !self.didShutdown, let window = self.window else { return reply.reject(.failed) }
            guard self.take == nil else { return reply.reject(.busy) }
            let take = VideoTake(self.session, Self.sessionQueue)
            self.take = take
            take.onEnded = { [weak self] reason in self?.onRecordingEnded?(reason) }
            let orientation = AVCaptureVideoOrientation(rawValue: window.windowScene?.interfaceOrientation.rawValue ?? 1) ?? .portrait
            take.start(options, orientation, configured: { [session = self.session, torch = self.torch, zoom = self.zoom] in
                // A session reconfigured may put the lamp out and the zoom back.
                Self.light(torch, session)
                Self.magnify(zoom, session)
            }, done: { [weak self] records in
                if records { return reply.resolve() }
                if self?.take === take { self?.take = nil }
                reply.reject(.failed)
            })
        }
    }

    /// `stopRecording` of both surfaces.
    func stopRecording<C: CameraCode>(_ reply: Reply<VideoRecording, C>) {
        guard let take, take.stoppable else { return reply.reject(.notRecording) }
        take.stop { [weak self] video in
            if self?.take === take { self?.take = nil }
            if let video { reply.resolve(video) } else { reply.reject(.failed) }
        }
    }

    /// `cancelRecording` of both surfaces.
    func cancelRecording<C: CameraCode>(_ reply: Reply<Void, C>) {
        guard let take else { return reply.resolve() }
        take.discard { [weak self] in
            if self?.take === take { self?.take = nil }
            reply.resolve()
        }
    }
}

// MARK: - AVCapturePhotoCaptureDelegate

/// One capture: the photo output holds its delegate weakly, so this keeps itself until the capture
/// is over (`didFinishCaptureFor` comes last, whatever happened) and completes exactly once.
private final class PhotoCapture: NSObject, AVCapturePhotoCaptureDelegate {
    private var completion: ((UIImage?) -> Void)?
    private var image: UIImage?
    private var keep: PhotoCapture?

    init(_ completion: @escaping (UIImage?) -> Void) {
        self.completion = completion
        super.init()
        keep = self
    }

    func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        guard error == nil, let data = photo.fileDataRepresentation() else { return }
        image = UIImage(data: data)
    }

    func photoOutput(_ output: AVCapturePhotoOutput, didFinishCaptureFor resolvedSettings: AVCaptureResolvedPhotoSettings, error: Error?) {
        completion?(image)
        completion = nil
        keep = nil
    }
}

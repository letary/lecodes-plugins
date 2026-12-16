//
//  VideoTake.swift — lecodes-plugins/camera
//
//  ONE recording of a CameraPreview's session, from `start` to the file taken or discarded. Its movie
//  output and the microphone are in the session only while it records: the microphone's indicator is
//  lit no longer than that, and a camera that never records pays nothing. The session may stop it at
//  any time (the preview left the screen, a call came in, the limit): what was recorded is kept.
//
//  AVCaptureMovieFileOutput writes QuickTime; the file handed over is an .mp4 — the same H.264 / AAC
//  samples in the other container (a passthrough export, nothing is encoded twice).
//
//  Threading: the session is touched on the preview's session queue alone (CameraPreview.swift); the
//  take's own state, and every callback, is the main thread's.
//

import AVFoundation
import LeCodes

final class VideoTake: NSObject, AVCaptureFileOutputRecordingDelegate {

    private enum State { case starting, recording, stopping, ended }

    private let session: AVCaptureSession
    private let queue: DispatchQueue
    private let output = AVCaptureMovieFileOutput()
    private let movie = VideoTake.temporary("mov")
    private let video = VideoTake.temporary("mp4")

    private var state = State.starting
    private var discarded = false
    private var seconds = 0.0
    /// The .mp4 is there.
    private var written = false
    private var started: ((Bool) -> Void)?
    /// Who waits for the end: `stop` or `discard`.
    private var waiting: [() -> Void] = []
    /// The output holds its delegate weakly: the take keeps itself until it is over.
    private var keep: VideoTake?

    // (the session queue's)
    private var microphone: AVCaptureDeviceInput?
    private var audioBefore: (AVAudioSession.Category, AVAudioSession.Mode, AVAudioSession.CategoryOptions)?

    /// It stopped with nobody asking. Not called for a take that never started, or a discarded one.
    var onEnded: ((RecordingEndReason) -> Void)?

    init(_ session: AVCaptureSession, _ queue: DispatchQueue) {
        self.session = session
        self.queue = queue
        super.init()
    }

    /// `done` hears whether it records. `configured` runs on the session queue after the session changed.
    func start(_ options: VideoOptions?, _ orientation: AVCaptureVideoOrientation, configured: @escaping () -> Void, done: @escaping (Bool) -> Void) {
        keep = self
        started = done
        queue.async { [self] in
            let ready = attach(options, orientation)
            configured()
            if ready { output.startRecording(to: movie, recordingDelegate: self) }
            else {
                detach()
                DispatchQueue.main.async { self.end(nil) }
            }
        }
    }

    var ended: Bool { state == .ended }

    /// Whether it records or has ended with a video to take.
    var stoppable: Bool { state == .recording || state == .ended }

    /// Stop and take the video: nil when nothing was encoded.
    func stop(_ done: @escaping (VideoRecording?) -> Void) {
        finish { [self] in
            // Mapped, not read: the pages outlive the file's name, which goes at once.
            let data = written ? try? Data(contentsOf: video, options: .mappedIfSafe) : nil
            try? FileManager.default.removeItem(at: video)
            guard let data, !data.isEmpty else { return done(nil) }
            done(VideoRecording(file: PluginFile(data: data, name: "video.mp4"), mimeType: "video/mp4", duration: seconds))
        }
    }

    /// Stop and forget, in any state.
    func discard(_ done: @escaping () -> Void = {}) {
        discarded = true
        finish { [self] in
            try? FileManager.default.removeItem(at: video)
            done()
        }
    }

    private func finish(_ then: @escaping () -> Void) {
        if state == .ended { return then() }
        waiting.append(then)
        // (one still starting is stopped when it has started: `didStartRecordingTo`)
        guard state == .recording else { return }
        state = .stopping
        queue.async { [output] in output.stopRecording() }
    }

    // MARK: - the session (its queue)

    private func attach(_ options: VideoOptions?, _ orientation: AVCaptureVideoOrientation) -> Bool {
        guard session.isRunning, !session.inputs.isEmpty else { return false }
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        if options?.audio != false {
            let audio = AVAudioSession.sharedInstance()
            audioBefore = (audio.category, audio.mode, audio.categoryOptions)
            guard let device = AVCaptureDevice.default(for: .audio), let input = try? AVCaptureDeviceInput(device: device),
                  session.canAddInput(input) else { return false }
            session.addInput(input)
            microphone = input
        }
        guard session.canAddOutput(output) else { return false }
        session.addOutput(output)
        guard let connection = output.connection(with: .video) else { return false }
        if connection.isVideoOrientationSupported { connection.videoOrientation = orientation }
        if output.availableVideoCodecTypes.contains(.h264) {
            var settings: [String: Any] = [AVVideoCodecKey: AVVideoCodecType.h264]
            if output.supportedOutputSettingsKeys(for: connection).contains(AVVideoCompressionPropertiesKey) {
                settings[AVVideoCompressionPropertiesKey] = [AVVideoAverageBitRateKey: Int(max(0.1, min(options?.bitrate ?? 6, 100)) * 1_000_000)]
            }
            output.setOutputSettings(settings, for: connection)
        }
        output.maxRecordedDuration = CMTime(seconds: max(1, options?.maxDuration ?? 60_000) / 1000, preferredTimescale: 600)
        return true
    }

    private func detach() {
        session.beginConfiguration()
        session.removeOutput(output)
        if let microphone { session.removeInput(microphone) }
        session.commitConfiguration()
        microphone = nil
        // The session turned the app's audio to recording for the microphone: back to what it was.
        if let (category, mode, options) = audioBefore { try? AVAudioSession.sharedInstance().setCategory(category, mode: mode, options: options) }
        audioBefore = nil
    }

    // MARK: - AVCaptureFileOutputRecordingDelegate

    func fileOutput(_ output: AVCaptureFileOutput, didStartRecordingTo fileURL: URL, from connections: [AVCaptureConnection]) {
        DispatchQueue.main.async { [self] in
            guard state == .starting else { return }
            state = .recording
            started?(!discarded)
            started = nil
            guard !waiting.isEmpty else { return }
            state = .stopping
            queue.async { [output] in output.stopRecording() }
        }
    }

    func fileOutput(_ output: AVCaptureFileOutput, didFinishRecordingTo outputFileURL: URL, from connections: [AVCaptureConnection], error: Error?) {
        let recorded = output.recordedDuration.seconds
        // An error that left a whole file (the limit, an interruption) says so.
        let whole = error == nil || (error as NSError?)?.userInfo[AVErrorRecordingSuccessfullyFinishedKey] as? Bool == true
        let reason: RecordingEndReason = (error as? AVError)?.code == .maximumDurationReached ? .maxDuration : whole ? .interrupted : .failed
        queue.async { [self] in
            detach()
            guard whole else { return DispatchQueue.main.async { self.end(reason) } }
            export { done in
                DispatchQueue.main.async {
                    self.seconds = recorded.isFinite ? recorded : 0
                    self.written = done
                    self.end(done ? reason : .failed)
                }
            }
        }
    }

    private func export(_ done: @escaping (Bool) -> Void) {
        guard let export = AVAssetExportSession(asset: AVURLAsset(url: movie), presetName: AVAssetExportPresetPassthrough) else { return done(false) }
        export.outputURL = video
        export.outputFileType = .mp4
        export.shouldOptimizeForNetworkUse = true
        export.exportAsynchronously { done(export.status == .completed) }
    }

    /// Over, on the main thread: the file is there or will not be.
    private func end(_ reason: RecordingEndReason?) {
        let unasked = state == .recording
        state = .ended
        try? FileManager.default.removeItem(at: movie)
        started?(false)
        started = nil
        let then = waiting
        waiting = []
        then.forEach { $0() }
        if unasked, let reason { onEnded?(reason) }
        keep = nil
    }

    private static func temporary(_ type: String) -> URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("lecodes-video-\(UUID().uuidString).\(type)")
    }
}

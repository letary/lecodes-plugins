//
//  ScreenRecorderService.swift — lecodes-plugins/screen-recorder
//
//  The service and ONE recording of the screen (ScreenTake), from `start` to the file taken or
//  discarded. ReplayKit's in-app capture (startCapture) hands over the frames and the app's sound
//  (dropped by the writer when it is not wanted), and a writer of our own (ScreenWriter.swift) makes the .mp4 — not startRecording /
//  stopRecording(withOutput:): when the SYSTEM ends a recording (the red status bar, the app sent
//  away) only our own writer still has what was recorded, and the contract keeps it. The microphone
//  stays off.
//
//  The system's recorder is one: a take holds it from startCapture until its stop is done, across
//  sessions (`ScreenTake.holder`); a start meanwhile is `busy` — also while the system asks the
//  user, a dialog nobody can take away.
//
//  The channel (the calls, the options, the codes) is ScreenRecorder.gen.swift, generated from
//  contract.d.ts. Threading: the calls, a take's state and every callback are the main thread's;
//  ReplayKit's samples go straight to the writer's queue.
//

import Foundation
import LeCodes
import ReplayKit
import UIKit

final class ScreenRecorderService: ScreenRecorderPlugin {

    private let events: ScreenRecorderEvents
    /// The recording under way, or the one that ended and waits for stop().
    private var take: ScreenTake?

    init(_ events: ScreenRecorderEvents) {
        self.events = events
    }

    func start(_ options: ScreenRecordOptions?, _ reply: Reply<Void, ScreenRecorderCode>) {
        let recorder = RPScreenRecorder.shared()
        guard take == nil, ScreenTake.holder == nil, !recorder.isRecording else { return reply.reject(.busy) }
        // (screen mirroring, a restriction)
        guard recorder.isAvailable else { return reply.reject(.unavailable) }
        let take = ScreenTake(limit: max(1, options?.maxDuration ?? 60_000) / 1000, sound: options?.audio == true)
        self.take = take
        take.onEnded = { [events] reason in events.ended(reason: reason) }
        take.start { [weak self] code in
            guard let code else { return reply.resolve() }
            if self?.take === take { self?.take = nil }
            reply.reject(code)
        }
    }

    func stop(_ reply: Reply<ScreenRecording, ScreenRecorderCode>) {
        guard let take, take.stoppable else { return reply.reject(.notRecording) }
        take.stop { [weak self] video in
            if self?.take === take { self?.take = nil }
            if let video { reply.resolve(video) } else { reply.reject(.failed) }
        }
    }

    func cancel(_ reply: Reply<Void, ScreenRecorderCode>) {
        guard let take else { return reply.resolve() }
        self.take = nil
        take.discard { reply.resolve() }
    }

    func close() {
        take?.discard {}
        take = nil
    }
}

/// One recording. Main thread.
final class ScreenTake: NSObject, RPScreenRecorderDelegate {

    private enum State { case asking, recording, ending, ended }

    /// The take that has the system's recorder: from startCapture until stopCapture is done, or the
    /// start failed. It also keeps the take alive that long.
    private(set) static var holder: ScreenTake?

    /// It stopped with nobody asking; the reason is "failed" when no file plays. Not called for a
    /// discarded take.
    var onEnded: ((ScreenRecordingEndReason) -> Void)?

    private let recorder = RPScreenRecorder.shared()
    private let writer: ScreenWriter
    private let limit: TimeInterval
    private var state = State.asking
    private var discarded = false
    /// startCapture succeeded and its stopCapture is not done.
    private var capturing = false
    private var started: ((ScreenRecorderCode?) -> Void)?
    /// Who waits for the end: `stop` or `discard`.
    private var waiting: [() -> Void] = []
    private var video: ScreenRecording?
    private var timer: Timer?
    private var background: NSObjectProtocol?

    init(limit: TimeInterval, sound: Bool) {
        self.limit = limit
        writer = ScreenWriter(sound: sound)
        super.init()
    }

    /// Ask the user and capture. `done` hears nil once it records, else the code `start` rejects with.
    func start(_ done: @escaping (ScreenRecorderCode?) -> Void) {
        Self.holder = self
        started = done
        writer.onFailure = { [weak self] in DispatchQueue.main.async { self?.end(.failed) } }
        recorder.isMicrophoneEnabled = false
        recorder.delegate = self
        // Both blocks come off the main thread. ReplayKit may keep the handler past the take: it holds
        // nothing.
        recorder.startCapture(handler: { [weak self, weak writer] sample, type, error in
            if error != nil { return DispatchQueue.main.async { self?.end(.interrupted) } }
            switch type {
            case .video: writer?.append(sample, isVideo: true)
            case .audioApp: writer?.append(sample, isVideo: false)
            default: break
            }
        }, completionHandler: { [weak self] error in
            DispatchQueue.main.async { self?.began(error) }
        })
    }

    /// It records, or has ended (or is ending) with a video to take.
    var stoppable: Bool { state != .asking }

    /// Stop and take the video: nil when nothing was encoded.
    func stop(_ done: @escaping (ScreenRecording?) -> Void) {
        finish { [self] in done(video) }
    }

    /// Stop and forget, in any state. Asking, it does not wait for the user: the start fails now and
    /// a capture the user allows later is stopped at once.
    func discard(_ done: @escaping () -> Void) {
        discarded = true
        onEnded = nil
        guard state != .asking else {
            settle(.failed)
            return done()
        }
        finish { [self] in
            video = nil
            done()
        }
    }

    private func finish(_ then: @escaping () -> Void) {
        if state == .ended { return then() }
        waiting.append(then)
        end(nil)
    }

    /// startCapture answered: the user allowed it, or not, or the system refused.
    private func began(_ error: Error?) {
        guard state == .asking else { return }
        if let error {
            state = .ended
            if recorder.delegate === self { recorder.delegate = nil }
            writer.finish(keep: false) { _ in }
            settle(Self.code(error))
            return release()
        }
        state = .recording
        capturing = true
        if discarded { return end(nil) }
        settle(nil)
        // (common modes: the limit holds while the user scrolls too)
        let timer = Timer(timeInterval: limit, repeats: false) { [weak self] _ in self?.end(.maxDuration) }
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer
        // In the background the app is not drawn and ReplayKit stops sending: the recording is over.
        background = NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            self?.end(.interrupted)
        }
    }

    /// Stop capturing and close the file: by a call (nil) or on its own.
    private func end(_ reason: ScreenRecordingEndReason?) {
        guard state == .recording else { return }
        state = .ending
        timer?.invalidate()
        timer = nil
        if let background { NotificationCenter.default.removeObserver(background) }
        background = nil
        if recorder.delegate === self { recorder.delegate = nil }
        // The file does not wait for the system's stop (it may already be stopped); the next start does.
        recorder.stopCapture { [weak self] _ in
            DispatchQueue.main.async {
                self?.capturing = false
                self?.release()
            }
        }
        writer.finish(keep: !discarded) { [weak self] seconds in
            DispatchQueue.main.async { self?.ended(reason, seconds) }
        }
    }

    private func ended(_ reason: ScreenRecordingEndReason?, _ seconds: Double?) {
        state = .ended
        // Mapped, not read: the pages outlive the file's name, which goes at once.
        if !discarded, let seconds, let data = try? Data(contentsOf: writer.url, options: .mappedIfSafe), !data.isEmpty {
            video = ScreenRecording(file: PluginFile(data: data, name: "screen.mp4"), mimeType: "video/mp4", duration: seconds)
        }
        try? FileManager.default.removeItem(at: writer.url)
        let then = waiting
        waiting = []
        then.forEach { $0() }
        if let reason { onEnded?(video == nil ? .failed : reason) }
        onEnded = nil
        release()
    }

    private func settle(_ code: ScreenRecorderCode?) {
        let done = started
        started = nil
        done?(code)
    }

    /// Over and the system's recorder free: the next take may start.
    private func release() {
        guard state == .ended, !capturing, Self.holder === self else { return }
        Self.holder = nil
    }

    private static func code(_ error: Error) -> ScreenRecorderCode {
        let error = error as NSError
        guard error.domain == RPRecordingErrorDomain else { return .failed }
        switch RPRecordingErrorCode(rawValue: error.code) {
        case .userDeclined?: return .denied
        case .disabled?, .carPlay?: return .unavailable
        case .attemptToStartInRecordingState?: return .busy
        default: return .failed
        }
    }

    // MARK: - RPScreenRecorderDelegate (any thread)

    func screenRecorderDidChangeAvailability(_ screenRecorder: RPScreenRecorder) {
        DispatchQueue.main.async { [self] in
            if !recorder.isAvailable { end(.interrupted) }
        }
    }

    func screenRecorder(_ screenRecorder: RPScreenRecorder, didStopRecordingWith previewViewController: RPPreviewViewController?, error: Error?) {
        DispatchQueue.main.async { [self] in end(.interrupted) }
    }
}

//
//  ScreenWriter.swift — lecodes-plugins/screen-recorder
//
//  ONE .mp4 from the capture's sample buffers (AVAssetWriter): H.264 at about 6 Mbit/s with the
//  longer side at most 1920, and, when it is wanted, the app's sound as AAC. Plain CMSampleBuffers in, so it is tried
//  without ReplayKit too.
//
//  The size is the first frame's (scaled down, even): a frame of another size later (a rotation) is
//  fitted into it, letterboxed, not refused. The file starts at the first frame; sound before it is
//  dropped. A still screen sends no frames, so the file ends at the newest sample's time plus the
//  time since it came — the recording's length, not the last change's — with the newest frame
//  repeated there: a track ends at its last frame, whatever the session's end says.
//
//  Threading: all of it on one serial queue; `append` and `finish` from any thread.
//

import AVFoundation
import ImageIO
import ReplayKit

final class ScreenWriter {

    /// Where the file is written; the one who takes it removes it.
    let url = FileManager.default.temporaryDirectory.appendingPathComponent("lecodes-screen-\(UUID().uuidString).mp4")
    /// The file failed while recording. Once, on the writer's queue, never after `finish`. Set
    /// before the first `append`.
    var onFailure: (() -> Void)?

    private let queue = DispatchQueue(label: "lecodes.screen-recorder.writer")
    /// The file has a track of the sound.
    private let sound: Bool

    init(sound: Bool) { self.sound = sound }

    // The queue's:
    private var writer: AVAssetWriter?
    private var video: AVAssetWriterInput?
    private var audio: AVAssetWriterInput?
    private var first = CMTime.invalid
    /// The newest frame's time: a frame not after it is dropped — the writer would fail the whole
    /// file on it.
    private var lastFrame = CMTime.negativeInfinity
    private var newest: CMSampleBuffer?
    /// The latest end of a sample written, and when (uptime seconds) it came.
    private var last = CMTime.negativeInfinity
    private var lastAt = 0.0
    /// Nothing more is taken: finished or failed.
    private var closed = false

    /// A sample of the capture: a frame, or (`isVideo` false) the app's sound. ReplayKit's order is
    /// kept: one queue.
    func append(_ sample: CMSampleBuffer, isVideo: Bool) {
        queue.async { [self] in
            let time = CMSampleBufferGetPresentationTimeStamp(sample)
            // (an invalid time compares greater than every other)
            guard !closed, CMSampleBufferDataIsReady(sample), time.isNumeric else { return }
            if isVideo {
                if writer == nil, !open(sample, time) { return fail() }
                // (an encoder behind the screen: the frame is dropped)
                guard let video, time > lastFrame, video.isReadyForMoreMediaData else { return }
                guard video.append(sample) else { return fail() }
                lastFrame = time
                newest = sample
                wrote(time)
            } else {
                // Sound before the first frame (no writer yet, or earlier) is dropped.
                guard let audio, time >= first, audio.isReadyForMoreMediaData else { return }
                guard audio.append(sample) else { return fail() }
                let duration = CMSampleBufferGetDuration(sample)
                wrote(duration.isNumeric ? time + duration : time)
            }
        }
    }

    /// Close the file: `done` hears its seconds, nil when no file plays (no frame, a failure, or
    /// `keep` false) — and then nothing is left on disk. `done` runs on another thread.
    func finish(keep: Bool, _ done: @escaping (Double?) -> Void) {
        queue.async { [self] in
            closed = true
            onFailure = nil
            let (writer, video, audio, newest) = (self.writer, self.video, self.audio, self.newest)
            (self.writer, self.video, self.audio, self.newest) = (nil, nil, nil, nil)
            let end = last.isNumeric ? last + CMTime(seconds: ProcessInfo.processInfo.systemUptime - lastAt, preferredTimescale: 1_000_000_000) : first
            guard keep, let writer, let video, writer.status == .writing, end > first else {
                if writer?.status == .writing { writer?.cancelWriting() }
                try? FileManager.default.removeItem(at: url)
                return done(nil)
            }
            // (an append to an input that is not ready raises: the tail is lost then, not the app)
            if let newest, end > lastFrame, video.isReadyForMoreMediaData, let held = Self.retimed(newest, end) { video.append(held) }
            video.markAsFinished()
            audio?.markAsFinished()
            writer.endSession(atSourceTime: end)
            let seconds = (end - first).seconds
            writer.finishWriting { [url] in
                guard writer.status == .completed else {
                    try? FileManager.default.removeItem(at: url)
                    return done(nil)
                }
                done(seconds)
            }
        }
    }

    // MARK: - the queue's

    /// The writer, sized by the first frame.
    private func open(_ sample: CMSampleBuffer, _ time: CMTime) -> Bool {
        guard let image = CMSampleBufferGetImageBuffer(sample),
              let writer = try? AVAssetWriter(outputURL: url, fileType: .mp4) else { return false }
        let width = CVPixelBufferGetWidth(image), height = CVPixelBufferGetHeight(image)
        let scale = min(1, 1920 / Double(max(width, height, 1)))
        let even = { (side: Int) in max(2, Int(Double(side) * scale) & ~1) }
        let video = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: even(width),
            AVVideoHeightKey: even(height),
            AVVideoScalingModeKey: AVVideoScalingModeResizeAspect,
            AVVideoCompressionPropertiesKey: [
                AVVideoAverageBitRateKey: 6_000_000,
                AVVideoProfileLevelKey: AVVideoProfileLevelH264HighAutoLevel,
            ],
        ])
        video.expectsMediaDataInRealTime = true
        video.transform = Self.upright(sample)
        guard writer.canAdd(video) else { return false }
        writer.add(video)
        var audio: AVAssetWriterInput?
        if sound {
            let input = AVAssetWriterInput(mediaType: .audio, outputSettings: [
                AVFormatIDKey: kAudioFormatMPEG4AAC,
                AVSampleRateKey: 44_100,
                AVNumberOfChannelsKey: 2,
                AVEncoderBitRateKey: 128_000,
            ])
            input.expectsMediaDataInRealTime = true
            guard writer.canAdd(input) else { return false }
            writer.add(input)
            audio = input
        }
        // The index at the front: a shared clip starts playing before it is all downloaded.
        writer.shouldOptimizeForNetworkUse = true
        guard writer.startWriting() else { return false }
        writer.startSession(atSourceTime: time)
        (self.writer, self.video, self.audio, first) = (writer, video, audio, time)
        return true
    }

    private func wrote(_ end: CMTime) {
        guard end > last else { return }
        last = end
        lastAt = ProcessInfo.processInfo.systemUptime
    }

    private func fail() {
        closed = true
        if writer?.status == .writing { writer?.cancelWriting() }
        (writer, video, audio, newest) = (nil, nil, nil, nil)
        try? FileManager.default.removeItem(at: url)
        onFailure?()
        onFailure = nil
    }

    private static func retimed(_ sample: CMSampleBuffer, _ time: CMTime) -> CMSampleBuffer? {
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: time, decodeTimeStamp: .invalid)
        var copy: CMSampleBuffer?
        CMSampleBufferCreateCopyWithNewTiming(allocator: nil, sampleBuffer: sample, sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleBufferOut: &copy)
        return copy
    }

    /// ReplayKit may hand frames over in the screen's native orientation, with the turn that shows
    /// them upright attached: the track carries the first frame's turn.
    private static func upright(_ sample: CMSampleBuffer) -> CGAffineTransform {
        let raw = (CMGetAttachment(sample, key: RPVideoSampleOrientationKey as CFString, attachmentModeOut: nil) as? NSNumber)?.uint32Value
        switch raw.flatMap(CGImagePropertyOrientation.init) {
        case .right?: return CGAffineTransform(rotationAngle: .pi / 2)
        case .left?: return CGAffineTransform(rotationAngle: -.pi / 2)
        case .down?: return CGAffineTransform(rotationAngle: .pi)
        default: return .identity
        }
    }
}

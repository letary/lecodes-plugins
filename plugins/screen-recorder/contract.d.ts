// screen-recorder — a video of the app's screen, to a file: a clip of a game to share, a bug to show.
// One recording at a time, the shape of the camera's video: start, then `stop()` for the file or
// `cancel()` to discard it.
//
// The SYSTEM asks the user, not the app: there is no `@permission` here and nothing to ask earlier.
// iOS (ReplayKit, RPScreenRecorder) records this app alone and asks now and then; Android
// (MediaProjection) asks before EVERY recording and lends the whole screen — with what else is on it,
// notifications too (on some phones the user may pick the app alone). Refused is `denied`.
// When the app leaves the screen the recording ends, on both: what comes after is not the app's.
//
// The sound: iOS records the app's own. Android records the picture alone for now (the app's sound
// takes AudioPlaybackCapture, the microphone permission and an encoder of our own). The microphone
// is recorded by neither.
//
// The file crosses as every File does — its bytes held by the host — hence the default limit of a
// minute. H.264 in an .mp4 on both.

import type { File, Service, f64 } from "lecodes-sdk/plugin"

export interface ScreenRecordOptions {
  /** Stop on its own after this many ms: `ended` fires with "maxDuration", `stop()` then returns the
   *  video. Default 60000. */
  maxDuration?: f64
}

/** Why a recording stopped on its own: its limit; the app left the screen (the home button,
 *  another app, the screen locked) or the system stopped it; the recorder failed. */
export type ScreenRecordingEndReason = "maxDuration" | "interrupted" | "failed"

export interface ScreenRecording {
  /** The video — `screen.mp4`. */
  file: File
  /** "video/mp4". */
  mimeType: string
  /** Seconds. */
  duration: f64
}

export interface ScreenRecorderParams {}

export interface ScreenRecorderEvents {
  /** The recording stopped on its own. What was recorded is kept until `stop()` (which returns it)
   *  or `cancel()`. */
  ended: { reason: ScreenRecordingEndReason }
}

export interface ScreenRecorder extends Service<"screenRecorder", ScreenRecorderParams, ScreenRecorderEvents> {
  /** Ask the user and start recording. Settles when it records. `busy`: a recording is there already
   *  (stop or cancel it first), or the user is being asked. `denied`: the user refused.
   *  `unavailable`: the system does not record now (iOS: screen mirroring, a restriction). `failed`:
   *  anything else.
   *  @rejects busy denied unavailable failed */
  start(options?: ScreenRecordOptions): Promise<void>
  /** Stop and get the video (also after `ended`: it was kept). `failed`: nothing could be encoded.
   *  @rejects notRecording failed */
  stop(): Promise<ScreenRecording>
  /** Stop and discard. Nothing to discard is not an error. */
  cancel(): Promise<void>
}

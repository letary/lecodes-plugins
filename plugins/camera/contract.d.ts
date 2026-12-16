// camera — a live camera preview with still capture and video recording, on two surfaces with one set of methods
// (CameraMethods): the fullscreen VIEW "camera" (`CameraView`: its own layer, `Router.push`, widgets
// over it) and the HOST NODE "camera" (`UICameraNode`: a box in a screen's layout,
// docs/plans/host-node-plan.md in core). On every platform both are one preview class under two
// thin instances — on the web a <video> over getUserMedia, the node's on Web Lite (the web player
// draws no host node: an empty box there).
// The contract of the WIRE: what the app-facing wrappers (sdk/) and the halves (ios/, android/,
// web/) agree on. The generator reads this file; nothing else describes the channel.
//
// The camera permission: the View's wrapper asks for it before the View is presented (the current
// destination stays on screen meanwhile); the node's half asks for it itself, before its preview
// starts, and sends `error` when it is denied.
//
// The flash — the LED beside the camera — is ONE setting of the camera, like its facing
// (`flashMode`): fired for a photo ("on", "auto": when the scene is dark) or lit as a lamp while the
// preview is live ("torch"). The lamp is the camera's own: it goes dark when the preview stops (the
// View closed, the node released or off screen). The `torch` plugin is the lamp WITHOUT a camera —
// and cannot light it under an open one (Android: "busy").
//
// The facing and the flash are SETTINGS (`@sets`): the params / props are what a camera starts with,
// `setFacingMode` / `setFlashMode` change them — a call that settles when the camera has it and
// rejects where it is asked — and the wrappers read them (`facingMode`, `flashMode`), following a
// call that went through. `error` is for what nobody asked for (the camera taken by another app).

//
// The ZOOM is a setting too, in the measure people know: 1 is the main lens, 0.5 the ultra-wide. A
// half opens the camera that spans the phone's lenses where the system offers one — the system then
// switches the lenses itself as the zoom changes — else the main lens, zoomed digitally. What the
// camera shown can do is the event `zoomRange`, sent before the preview or a switch is answered.
//
// A VIDEO is recorded off the running preview: `startRecording`, then `stopRecording` for the file or
// `cancelRecording` to discard it (the shape of the audio-recorder plugin). The microphone is asked
// for by the halves (a need that depends on an argument: `audio`), through the host's one permission
// service. H.264 + AAC in an .mp4 on iOS and Android; what the browser's MediaRecorder gives on the
// web (mp4 where it can, else webm): `mimeType` says which. The file crosses as every File does — its
// bytes held by the host — hence the default limit of a minute.

import type { File, UIHostNode, View, f64 } from "lecodes-sdk/plugin"

export type Facing = "front" | "back"

/** What the camera's LED does: nothing; fires for every photo; fires for a photo of a dark scene;
 *  stays lit as a lamp while the preview is live (and through a photo). */
export type FlashMode = "off" | "on" | "auto" | "torch"

export interface CameraParams {
  /** Default "back". */
  facingMode?: Facing
  /** Default "off". */
  flashMode?: FlashMode
  /** Default 1. */
  zoom?: f64
}

/** The node's props: the View's params — what the node's camera starts with. */
export interface CameraProps {
  /** Default "back". */
  facingMode?: Facing
  /** Default "off". */
  flashMode?: FlashMode
  /** Default 1. */
  zoom?: f64
}

export interface VideoOptions {
  /** Record the sound too: the microphone, its permission asked on the first recording. Default true. */
  audio?: boolean
  /** Stop on its own after this many ms: `recordingEnded` fires with "maxDuration", `stopRecording()`
   *  then returns the video. Default 60000. */
  maxDuration?: f64
  /** Megabits per second of the picture. Default 6 (about 45 MB a minute). */
  bitrate?: f64
}

/** Why a recording stopped on its own: its limit; the preview left the screen or the camera was
 *  taken; the encoder failed. */
export type RecordingEndReason = "maxDuration" | "interrupted" | "failed"

export interface VideoRecording {
  /** The video — `video.mp4`, on the web `video.webm` where the browser writes no mp4. */
  file: File
  /** "video/mp4" or "video/webm" — the container, without codec parameters. */
  mimeType: string
  /** Seconds. */
  duration: f64
}

export interface CameraEvents {
  /** The preview could not start or stopped (no camera, the stream was refused). */
  error: { message: string }
  /** The zoom the camera shown can do: sent when a camera is opened, the first and after a switch.
   *  Both 1: none. */
  zoomRange: { min: f64, max: f64 }
  /** The recording stopped on its own. What was recorded is kept until `stopRecording()` (which
   *  returns it) or `cancelRecording()`. */
  recordingEnded: { reason: RecordingEndReason }
}

/** The methods of both surfaces: the View's and the node's, one implementation per platform. */
export interface CameraMethods {
  /** Capture a still frame as a JPEG.
   *  @rejects failed */
  takePhoto(): Promise<File>
  /** Switch the camera. Settles when the camera asked for is the one shown (before the preview
   *  starts: the one it will start on). `unavailable`: the device has no camera of that facing —
   *  nothing changed, the camera shown stays. `failed`: it could not be opened. `busy`: a video is
   *  being recorded — nothing changed.
   *  @sets facingMode
   *  @rejects unavailable failed busy */
  setFacingMode(mode: Facing): Promise<void>
  /** Set what the flash does. `unavailable`: the camera shown has no such mode (no LED; a front
   *  camera has no lamp; the web fires nothing for a photo) — nothing changed. A mode a camera took
   *  is kept across a switch: quiet on a camera without it, back with the one that has it.
   *  @sets flashMode
   *  @since 2
   *  @rejects unavailable */
  setFlashMode(mode: FlashMode): Promise<void>
  /** Zoom: 1 is the main lens, 2 twice as near. A value out of the camera's `zoomRange` is its
   *  nearest end. Kept across a switch; works while recording.
   *  @sets zoom
   *  @since 3 */
  setZoom(zoom: f64): Promise<void>
  /** Start recording a video of the camera shown. Settles when it records. `busy`: a recording is
   *  there already (stop or cancel it first). `denied`: no microphone permission (`audio: false`
   *  needs none). `failed`: the preview does not run, or the device cannot record.
   *  @since 3
   *  @rejects busy denied failed */
  startRecording(options?: VideoOptions): Promise<void>
  /** Stop and get the video (also after `recordingEnded`: it was kept). `failed`: nothing could be
   *  encoded.
   *  @since 3
   *  @rejects notRecording failed */
  stopRecording(): Promise<VideoRecording>
  /** Stop and discard. Nothing to discard is not an error.
   *  @since 3 */
  cancelRecording(): Promise<void>
}

export interface CameraView extends View<"camera", CameraParams, CameraEvents>, CameraMethods {}

/** The camera as a node of the layout: a box in a screen, sized by its styles, filled by the live
 *  preview (aspect-fill); the holder paints the box (radius, border, shadow) over it. The half asks
 *  for the camera permission before the preview starts; denied, the node sends `error`. */
export interface UICamera extends UIHostNode<"camera", CameraProps, CameraEvents>, CameraMethods {}

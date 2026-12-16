// CameraView — the device camera (a live preview, photos, videos, the flash, the zoom) as a view the app opens
// fullscreen (`await camera.open()`) or pushes (`Router.push(camera)`): a destination, never a
// child of a screen. `takePhoto()` returns a `File`: a texture source, a `FormData` value, a share.
// The preview as a node of a screen's layout is `UICameraNode` (cameraNode.ts).
//
// Hand-written over the generated wire for ONE reason: the permission is asked BEFORE the view is
// presented, while the current destination stays visible. (The node's half asks for it itself:
// a node is no destination.) Nothing else is shared with the node's wrapper: both are thin.
//
// The camera's settings — its facing, its flash — are the contract's (`@sets`), so their shape is
// the generated base's, the node's too: a constructor option to start with, a read-only property
// (`facingMode`, `flashMode`), a call that changes it and rejects where it is asked
// (`setFacingMode`, `setFlashMode`) — before the view is first presented, what it opens with.
// Here only their defaults are filled in, so the properties always answer.

import { prepareCamera, type File, type NativeView, type PresentOptions } from "lecodes-sdk/plugin"
import { CameraViewBase, NAME } from "./camera.CameraView.gen"
import type { Facing, FlashMode, RecordingEndReason, VideoOptions, VideoRecording } from "../contract"

export type CameraFacing = Facing
/** What the camera's LED does: `"off"`; `"on"` — fires for every photo; `"auto"` — fires for a
 *  photo of a dark scene; `"torch"` — stays lit as a lamp while the preview is on screen. */
export type CameraFlashMode = FlashMode

/** `startRecording(options)`: `audio`, `maxDuration` (ms), `bitrate` (megabits per second). */
export type CameraVideoOptions = VideoOptions
/** What `stopRecording()` gives: the `file`, its `mimeType`, the `duration` in seconds. */
export type CameraVideo = VideoRecording
/** Why a recording stopped on its own. */
export type CameraRecordingEndReason = RecordingEndReason

/** What a camera can zoom, in `setZoom`'s measure. */
export interface CameraZoomRange { min: number, max: number }

/** What a camera starts with — `CameraView(options)`, `UICameraNode(options)`. */
export interface CameraOptions {
  /** The camera shown. Default "back". */
  facingMode?: CameraFacing
  /** What the flash does. Default "off". */
  flashMode?: CameraFlashMode
  /** The zoom it opens with. Default 1, the main lens. */
  zoom?: number
}

export interface CameraView extends NativeView {
  /** Request the camera permission, then present the preview. The current destination stays
   *  visible until the camera is ready; rejects if the permission is denied, the host has no
   *  camera, or another navigation superseded this one. */
  open(options?: PresentOptions): Promise<void>
  /** Capture a still frame as an image `File` (host-encoded). */
  takePhoto(): Promise<File>
  /** The camera shown — before the view is first presented, the one it opens on. Changed by
   *  `setFacingMode`. */
  readonly facingMode: CameraFacing
  /** What the flash is set to do. Changed by `setFlashMode`. */
  readonly flashMode: CameraFlashMode
  /** Switch between the front and the back camera. Resolves once the camera asked for is the one
   *  shown; rejects — the camera shown stays, `facingMode` too — with `"unavailable"` when the
   *  device has no camera of that facing, `"failed"` when it could not be opened. Before the view
   *  is first presented it sets the camera it opens on. */
  setFacingMode(facingMode: CameraFacing): Promise<void>
  /** Set what the flash — the LED beside the camera — does: `"on"` fires it for every photo,
   *  `"auto"` for a photo of a dark scene, `"torch"` keeps it lit as a lamp under the preview
   *  (and through a photo), `"off"` nothing. Rejects with `"unavailable"`, and nothing changes,
   *  when the camera shown has no such mode: no LED, the front camera's lamp, on the web any
   *  flash for a photo (a browser lights a torch at most, in Chrome on Android) — so a flash
   *  button can hide itself. A mode a camera took is kept across `setFacingMode`: quiet on a
   *  camera without it, back with the one that has it. The lamp goes dark when the view closes
   *  and is lit again when it is shown. */
  setFlashMode(mode: CameraFlashMode): Promise<void>
  /** The zoom: 1 is the main lens, 2 twice as near, below 1 the ultra-wide. Changed by `setZoom`. */
  readonly zoom: number
  /** What the camera shown can zoom: known once it is open (the event `"zoomRange"` says when), `{ min: 1, max: 1 }` before and
   *  where it cannot. A `min` below 1 means a wide lens: the place for a "0.5×" button. */
  readonly zoomRange: CameraZoomRange
  /** Zoom, at once, also while recording; a value out of `zoomRange` is its nearest end. Where the
   *  phone offers its lenses as one camera the system changes the lens by itself, else the zoom is
   *  digital. Kept across `setFacingMode`. Call it from a pinch or a slider as often as it moves. */
  setZoom(zoom: number): Promise<void>
  /** Record a video of the camera shown, with sound unless `audio: false`. Resolves once it
   *  records; rejects with `"busy"` when a recording is there already, `"denied"` without the
   *  microphone permission (asked here), `"failed"` when the preview does not run or the device
   *  cannot record. Stops on its own after `maxDuration` ms — a minute by default — or when the
   *  preview leaves the screen: `on("recordingEnded", ({ reason }) => …)`. The camera cannot be switched meanwhile (`"busy"`). */
  startRecording(options?: CameraVideoOptions): Promise<void>
  /** Stop and get the video: `file` (an MP4; on the web a WebM where the browser writes no MP4),
   *  `mimeType`, `duration` in seconds. Works after the recording stopped on its own too. Rejects
   *  with `"notRecording"`, or `"failed"` when nothing was encoded. */
  stopRecording(): Promise<CameraVideo>
  /** Stop the recording and discard it; nothing happens without one. */
  cancelRecording(): Promise<void>
}

class CameraViewElement extends CameraViewBase {
  constructor(options: CameraOptions = {}) {
    super({ facingMode: options.facingMode ?? "back", flashMode: options.flashMode ?? "off", zoom: options.zoom ?? 1 })
    this.on("zoomRange", (range: CameraZoomRange) => { this._range = range })
  }

  private _range: CameraZoomRange | undefined
  private _near(zoom: number): number {
    return this._range ? Math.min(Math.max(zoom, this._range.min), this._range.max) : zoom
  }
  get zoomRange(): CameraZoomRange { return this._range ?? { min: 1, max: 1 } }
  override get zoom(): number { return this._near(super.zoom ?? 1) }
  override setZoom(zoom: number): Promise<void> { return super.setZoom(this._near(zoom)) }

  /** @internal prepare-then-present (see Presentable._prepare). */
  _prepare(): Promise<void> { return prepareCamera(this) }

  override async open(options?: PresentOptions): Promise<void> {
    await this._prepare()
    super.open(options)
  }
}

/**
 * Create a camera view (default: the back camera, the flash off). `CameraView.supported` reports whether this
 * host has the capability — check it before offering the feature.
 */
// PURE IIFE so an app that never uses the camera tree-shakes the whole plugin away.
export const CameraView: {
  (options?: CameraOptions): CameraView
  /** Whether this host registered a "camera" view. */
  readonly supported: boolean
} = /*#__PURE__*/ (() => {
  const factory = (options?: CameraOptions): CameraView =>
    new CameraViewElement(options) as unknown as CameraView
  Object.defineProperty(factory, "supported", {
    get: (): boolean => CameraViewBase.supports(NAME),
  })
  return factory as any
})()

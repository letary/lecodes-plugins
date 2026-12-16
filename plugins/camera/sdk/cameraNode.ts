// UICameraNode — the device camera's live preview as a NODE of a screen's layout (contract.d.ts:
// the host node "camera"): a box sized by its styles like any element, filled by the preview
// (aspect-fill), with photos and videos. Drawn on iOS, Android and Web Lite (a <video> over
// getUserMedia); on the web player, desktop and in headless runs an empty box —
// `UICameraNode.supported` is false there. The fullscreen camera with widgets over it
// stays `CameraView` (camera.ts).
//
// Hand-written over the generated element (camera.UICamera.gen.ts, the class `UICameraNode`,
// imported as UICameraNodeBase) for the app's shape of it — CameraView's minus what only a View has
// (`open` / `close`, `onBack`, `widgets`). camera.ts holds no logic to share: its one job, the
// permission asked before presenting, is the node half's own here (a node is no destination) — it
// asks when the preview is about to start and sends `error` when denied. So this wrapper is thin:
//   - the camera's settings — its facing, its flash — are the contract's (`@sets`): their shape
//     is the generated element's, the View's too (camera.ts). Here only their defaults are filled
//     in, so `facingMode` / `flashMode` always answer;
//   - writing `facingMode` — the node's first API — still switches the camera: deprecated, it is
//     `setFacingMode` with its rejection sent to `console.error`;
//   - an `error` without a listener goes to `console.error` (a denied permission is never silent);
//   - default style `overflow: "hidden"` (the box clips the preview to its corners).

import type { File, HostNodeElement } from "lecodes-sdk/plugin"
import { UICameraNode as UICameraNodeBase, type UICameraNodeStyle } from "./camera.UICamera.gen"
import type {
  CameraFacing, CameraFlashMode, CameraOptions, CameraRecordingEndReason, CameraVideo, CameraVideoOptions, CameraZoomRange,
} from "./camera"

export type { UICameraNodeStyle }

/**
 * The camera's live preview as a node of the layout:
 *
 * ```ts
 * const camera = UICameraNode().style({ height: 300, borderRadius: 16 })
 * UIScreen(camera, UIButton(UIText("Shoot")).onClick(async () => show(await camera.takePhoto())))
 * ```
 *
 * The camera's settings are changed by calls that answer: `await camera.setFacingMode("front")`,
 * `await camera.setFlashMode("torch")` (the LED lit as a lamp; `"on"` / `"auto"` fire it for a
 * photo) — each rejects with `"unavailable"` where the device has no such camera or flash;
 * `camera.facingMode` / `camera.flashMode` read what it is set to.
 *
 * A box like any element: size it with its styles (a `height`, or `flexGrow` in a column); it
 * measures nothing itself. Its corners follow `borderRadius` (the node clips: `overflow: "hidden"`
 * is its default style). The camera permission is asked when the preview starts (right after the
 * node is first shown); denied, `onError` hears it and the box stays empty. Branch on
 * `UICameraNode.supported`: where it is `false` (the web player, desktop, headless runs, a build
 * without the `camera` plugin, a page that is not a secure context) the node is an empty box.
 */
export interface UICameraNode extends HostNodeElement<UICameraNodeStyle> {
  /** The camera shown. Default "back". Changed by `setFacingMode`; writing it is deprecated — it
   *  still switches the preview, but nothing answers (a facing the device lacks is `onError`). */
  facingMode: CameraFacing
  /** What the flash is set to do. Default "off". Changed by `setFlashMode`. */
  readonly flashMode: CameraFlashMode
  /** The preview could not start or stopped: the permission denied, the camera taken by another
   *  app. With no handler the message goes to `console.error`. */
  onError(callback: (error: { message: string }) => void): this
  /** Capture the current frame as an image `File` (a JPEG); rejects with "failed" when the camera
   *  has no frame to give (not started yet, the permission denied). */
  takePhoto(): Promise<File>
  /** Switch between the front and the back camera. Resolves once the camera asked for is the one
   *  shown; rejects — the camera shown stays, `facingMode` too — with `"unavailable"` when the
   *  device has no camera of that facing, `"failed"` when it could not be opened. */
  setFacingMode(facingMode: CameraFacing): Promise<void>
  /** Set what the flash — the LED beside the camera — does: `"on"` fires it for every photo,
   *  `"auto"` for a photo of a dark scene, `"torch"` keeps it lit as a lamp under the preview
   *  (and through a photo), `"off"` nothing. Rejects with `"unavailable"`, and nothing changes,
   *  when the camera shown has no such mode: no LED, the front camera's lamp, on the web any
   *  flash for a photo — so a flash button can hide itself. A mode a camera took is kept across
   *  `setFacingMode`: quiet on a camera without it, back with the one that has it. The lamp goes
   *  dark while the node is off screen. */
  setFlashMode(mode: CameraFlashMode): Promise<void>
  /** The zoom: 1 is the main lens, 2 twice as near, below 1 the ultra-wide. Changed by `setZoom`. */
  readonly zoom: number
  /** What the camera shown can zoom: known once it is open (`onZoomRange` says when), `{ min: 1, max: 1 }` before and
   *  where it cannot. A `min` below 1 means a wide lens: the place for a "0.5×" button. */
  readonly zoomRange: CameraZoomRange
  /** Zoom, at once, also while recording; a value out of `zoomRange` is its nearest end. Where the
   *  phone offers its lenses as one camera the system changes the lens by itself, else the zoom is
   *  digital. Kept across `setFacingMode`. Call it from a pinch or a slider as often as it moves. */
  setZoom(zoom: number): Promise<void>
  /** A camera was opened, the first or after a switch: what it can zoom. */
  onZoomRange(callback: (range: CameraZoomRange) => void): this
  /** Record a video of the camera shown, with sound unless `audio: false`. Resolves once it
   *  records; rejects with `"busy"` when a recording is there already, `"denied"` without the
   *  microphone permission (asked here), `"failed"` when the preview does not run or the device
   *  cannot record. Stops on its own after `maxDuration` ms — a minute by default — or when the
   *  preview leaves the screen: `onRecordingEnded`. The camera cannot be switched meanwhile (`"busy"`). */
  startRecording(options?: CameraVideoOptions): Promise<void>
  /** Stop and get the video: `file` (an MP4; on the web a WebM where the browser writes no MP4),
   *  `mimeType`, `duration` in seconds. Works after the recording stopped on its own too. Rejects
   *  with `"notRecording"`, or `"failed"` when nothing was encoded. */
  stopRecording(): Promise<CameraVideo>
  /** Stop the recording and discard it; nothing happens without one. */
  cancelRecording(): Promise<void>
  /** The recording stopped on its own: its limit (`"maxDuration"`), the preview off the screen or
   *  the camera taken (`"interrupted"`), the encoder (`"failed"`). What was recorded waits for
   *  `stopRecording()`. */
  onRecordingEnded(callback: (event: { reason: CameraRecordingEndReason }) => void): this
}

class CameraNodeElement extends UICameraNodeBase {
  private _errorHeard = false

  constructor(options: CameraOptions = {}) {
    super({ facingMode: options.facingMode ?? "back", flashMode: options.flashMode ?? "off", zoom: options.zoom ?? 1 })
    this._on("zoomRange", (range: CameraZoomRange) => { this._range = range })
    this._on("error", (error: { message: string }) => {
      if (!this._errorHeard) console.error(`UICameraNode: ${error.message}`)
    })
    this.style({ overflow: "hidden" })
  }

  private _range: CameraZoomRange | undefined
  private _near(zoom: number): number {
    return this._range ? Math.min(Math.max(zoom, this._range.min), this._range.max) : zoom
  }
  get zoomRange(): CameraZoomRange { return this._range ?? { min: 1, max: 1 } }
  override get zoom(): number { return this._near(super.zoom ?? 1) }
  override setZoom(zoom: number): Promise<void> { return super.setZoom(this._near(zoom)) }

  override onError(callback: (error: { message: string }) => void): this {
    this._errorHeard = true
    return super.onError(callback)
  }

  // Deprecated: the node's first API wrote the prop. (An accessor is overridden as a pair.)
  override get facingMode(): CameraFacing | undefined { return super.facingMode }
  override set facingMode(mode: CameraFacing | undefined) {
    this.setFacingMode(mode ?? "back").catch((e: unknown) => {
      console.error(`UICameraNode: ${e instanceof Error ? e.message : String(e)}`)
    })
  }
}

/**
 * Create a camera preview node — see {@link UICameraNode}. Default: the back camera, the flash off; default style
 * `overflow: "hidden"`.
 */
// PURE IIFE so an app that never builds a camera node tree-shakes it away.
export const UICameraNode: {
  (options?: CameraOptions): UICameraNode
  /** Does this host draw the camera node (iOS, Android and Web Lite with the `camera` plugin)? Read
   *  at run time, on every access. */
  readonly supported: boolean
} = /*#__PURE__*/ (() => {
  const factory = (options: CameraOptions = {}): UICameraNode =>
    new CameraNodeElement(options) as unknown as UICameraNode
  Object.defineProperty(factory, "supported", { get: (): boolean => UICameraNodeBase.supported })
  return factory as any
})()

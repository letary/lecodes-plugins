// CameraView — the device camera (a live preview + still capture + the flash) as a view the app opens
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
import type { Facing, FlashMode } from "../contract"

export type CameraFacing = Facing
/** What the camera's LED does: `"off"`; `"on"` — fires for every photo; `"auto"` — fires for a
 *  photo of a dark scene; `"torch"` — stays lit as a lamp while the preview is on screen. */
export type CameraFlashMode = FlashMode

/** What a camera starts with — `CameraView(options)`, `UICameraNode(options)`. */
export interface CameraOptions {
  /** The camera shown. Default "back". */
  facingMode?: CameraFacing
  /** What the flash does. Default "off". */
  flashMode?: CameraFlashMode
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
}

class CameraViewElement extends CameraViewBase {
  constructor(options: CameraOptions = {}) {
    super({ facingMode: options.facingMode ?? "back", flashMode: options.flashMode ?? "off" })
  }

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

// camera — a live camera preview with still capture, on two surfaces with one set of methods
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

import type { File, UIHostNode, View } from "lecodes-sdk/plugin"

export type Facing = "front" | "back"

/** What the camera's LED does: nothing; fires for every photo; fires for a photo of a dark scene;
 *  stays lit as a lamp while the preview is live (and through a photo). */
export type FlashMode = "off" | "on" | "auto" | "torch"

export interface CameraParams {
  /** Default "back". */
  facingMode?: Facing
  /** Default "off". */
  flashMode?: FlashMode
}

/** The node's props: the View's params — what the node's camera starts with. */
export interface CameraProps {
  /** Default "back". */
  facingMode?: Facing
  /** Default "off". */
  flashMode?: FlashMode
}

export interface CameraEvents {
  /** The preview could not start or stopped (no camera, the stream was refused). */
  error: { message: string }
}

/** The methods of both surfaces: the View's and the node's, one implementation per platform. */
export interface CameraMethods {
  /** Capture a still frame as a JPEG.
   *  @rejects failed */
  takePhoto(): Promise<File>
  /** Switch the camera. Settles when the camera asked for is the one shown (before the preview
   *  starts: the one it will start on). `unavailable`: the device has no camera of that facing —
   *  nothing changed, the camera shown stays. `failed`: it could not be opened.
   *  @sets facingMode
   *  @rejects unavailable failed */
  setFacingMode(mode: Facing): Promise<void>
  /** Set what the flash does. `unavailable`: the camera shown has no such mode (no LED; a front
   *  camera has no lamp; the web fires nothing for a photo) — nothing changed. A mode a camera took
   *  is kept across a switch: quiet on a camera without it, back with the one that has it.
   *  @sets flashMode
   *  @since 2
   *  @rejects unavailable */
  setFlashMode(mode: FlashMode): Promise<void>
}

export interface CameraView extends View<"camera", CameraParams, CameraEvents>, CameraMethods {}

/** The camera as a node of the layout: a box in a screen, sized by its styles, filled by the live
 *  preview (aspect-fill); the holder paints the box (radius, border, shadow) over it. The half asks
 *  for the camera permission before the preview starts; denied, the node sends `error`. */
export interface UICamera extends UIHostNode<"camera", CameraProps, CameraEvents>, CameraMethods {}

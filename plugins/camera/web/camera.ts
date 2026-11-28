// camera on the web: the live preview is a <video> fed by getUserMedia — ONE preview class
// (CameraPreview) behind the fullscreen View's instance and the host node's half (`UICameraNode`, Web
// Lite's `hostnode` feature), as on iOS and Android. `takePhoto` draws the current frame to a canvas
// and hands the JPEG over as a File. The front preview is mirrored like a phone's; the captured frame
// is not. The permission is the browser's own prompt, asked by getUserMedia when the preview starts;
// denied (or no camera), the preview sends `error` and stays black.
//
// A switch of the camera settles when the stream of the camera asked for plays; refused, the call
// rejects ("unavailable": the device has no such camera) and the camera that was shown is opened
// again — a browser lends a page one camera at a time, so the old stream is given up first.
//
// The flash: of the contract's modes the web has "torch" alone — the video track's `torch`
// constraint, where the browser has it (Chrome on Android, a back camera with a flash). A photo is a
// frame of the <video>, so nothing fires for it: `setFlashMode` rejects "unavailable" for "on" / "auto", and for "torch" without one. A new stream (a facing switch) starts dark: the mode is
// applied again.
//
// The channel is the contract's (../contract.d.ts): camera.gen.ts is generated from it, this file
// implements its CameraViewPlugin and UICameraNodeHalf.

import {
  CameraViewError, registerCameraView, registerUICameraNode,
  type CameraViewPlugin, type Facing, type FlashMode, type PluginFile, type PluginHost, type UICameraNodeHalf,
} from "./camera.gen"

/** The preview: a <video> filling `el`. An element taken out of the page pauses: shown again, it
 *  plays on. */
class CameraPreview {
  readonly el: HTMLElement
  private readonly video: HTMLVideoElement
  private readonly shown: IntersectionObserver | null
  private stream: MediaStream | null = null
  private destroyed = false
  /** The start in flight (or done): what a photo waits for. */
  private starting: Promise<void> = Promise.resolve()
  /** What the flash is set to do; "torch" lights the track's, wherever the stream's camera has one. */
  private flash: FlashMode = "off"

  constructor(private readonly doc: Document, private readonly events: { error(payload: { message: string }): void }, private facing: Facing, private readonly name: string) {
    this.el = doc.createElement("div")
    this.el.style.background = "#000"
    this.el.style.overflow = "hidden"
    const video = this.video = doc.createElement("video")
    video.autoplay = true
    video.muted = true
    video.playsInline = true
    video.setAttribute("playsinline", "")
    video.style.cssText = "position:absolute;inset:0;width:100%;height:100%;object-fit:cover"
    this.el.appendChild(video)
    this.shown = typeof IntersectionObserver === "undefined" ? null : new IntersectionObserver((entries) => {
      if (entries.some((e) => e.isIntersecting) && video.paused && video.srcObject) this.play()
    })
    this.shown?.observe(video)
  }

  private play(): Promise<void> {
    return this.video.play().catch(() => { /* autoplay policy — the muted preview still shows once playing is allowed */ })
  }

  private stop(): void {
    if (this.stream) for (const track of this.stream.getTracks()) track.stop()
    this.stream = null
  }

  /** (Re)start the preview on the current facing: the browser asks the permission. A refusal is
   *  the preview's `error`. */
  start(): Promise<void> {
    this.starting = this.open().then((refused) => {
      if (refused !== undefined && !this.destroyed) {
        this.events.error({ message: `${this.name}: ${refused instanceof Error ? refused.message : String(refused)}` })
      }
    })
    return this.starting
  }

  /** The stream of the current facing into the <video>: what the browser refused with, or
   *  undefined once it plays. Never rejects. */
  private async open(): Promise<unknown> {
    this.stop()
    let next: MediaStream
    try {
      next = await navigator.mediaDevices.getUserMedia({
        video: { facingMode: this.facing === "front" ? "user" : "environment" },
        audio: false,
      })
    } catch (e) {
      return e ?? new Error("the camera was refused")
    }
    if (this.destroyed) {
      for (const track of next.getTracks()) track.stop()
      return undefined
    }
    this.stream = next
    this.video.srcObject = next
    this.video.style.transform = this.facing === "front" ? "scaleX(-1)" : ""
    await this.play()
    if (this.flash === "torch") await this.light()
    return undefined
  }

  /** The stream's video track, when its camera has a torch the browser lets a page light. */
  private torchTrack(): MediaStreamTrack | null {
    const track = this.stream?.getVideoTracks()[0]
    // (`torch` is of the Image Capture spec: not in every lib.dom, not in every browser)
    const capabilities = track?.getCapabilities?.() as { torch?: boolean } | undefined
    return track && capabilities?.torch ? track : null
  }

  /** The track's torch follows the mode; a browser that refuses leaves it dark. */
  private async light(): Promise<void> {
    const torch = this.flash === "torch"
    await this.torchTrack()?.applyConstraints({ advanced: [{ torch } as MediaTrackConstraintSet] }).catch(() => {})
  }

  /** Set what the flash does. `strict` (a call, a node's prop): a mode the camera shown lacks
   *  is "unavailable" and nothing changes — "on" / "auto" always, "torch" without a track that has
   *  one. Not strict (what the View starts with), the mode is kept for the camera that has it. */
  async setFlashMode(mode: FlashMode, strict = true): Promise<void> {
    if (mode === this.flash) return
    if (strict && mode !== "off") {
      if (mode !== "torch") throw new CameraViewError("unavailable")
      await this.starting
      if (!this.torchTrack()) throw new CameraViewError("unavailable")
    }
    const lit = this.flash === "torch"
    this.flash = mode
    if ((mode === "torch") !== lit) await this.light()
  }

  /** The camera the preview starts on (before `start`). */
  setFirstFacing(mode: Facing): void { this.facing = mode }

  /** Switch the camera: settles when its stream plays. Refused, the camera that was shown is
   *  opened again and the call rejects — "unavailable" when the device has no such camera. */
  async setFacing(mode: Facing): Promise<void> {
    await this.starting
    if (mode === this.facing && this.stream) return
    const before = this.facing
    this.facing = mode
    const opening = this.open()
    this.starting = opening.then(() => {})
    const refused = await opening
    if (refused === undefined || this.destroyed) return
    if (before !== mode) {
      this.facing = before
      await this.start()
    }
    const name = (refused as { name?: string } | null)?.name
    throw new CameraViewError(name === "NotFoundError" || name === "OverconstrainedError" ? "unavailable" : "failed")
  }

  async takePhoto(): Promise<PluginFile> {
    await this.starting
    const video = this.video
    if (!this.stream || video.videoWidth === 0) throw new CameraViewError("failed")
    const canvas = this.doc.createElement("canvas")
    canvas.width = video.videoWidth
    canvas.height = video.videoHeight
    const ctx = canvas.getContext("2d")
    if (!ctx) throw new CameraViewError("failed")
    ctx.drawImage(video, 0, 0)
    const blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, "image/jpeg", 0.95))
    if (!blob) throw new CameraViewError("failed")
    return { data: await blob.arrayBuffer(), name: "image.jpg" }
  }

  destroy(): void {
    this.destroyed = true
    this.shown?.disconnect()
    this.stop()
    this.video.srcObject = null
  }
}

/** Register the half where the browser can serve it: getUserMedia exists only in secure contexts
 *  (https / localhost) — elsewhere the camera stays unsupported, like a shell without the plugin. */
export const register = (host: PluginHost): void => {
  if (typeof navigator === "undefined" || typeof navigator.mediaDevices?.getUserMedia !== "function") return

  registerCameraView(host, (params, events, doc): CameraViewPlugin => {
    const preview = new CameraPreview(doc, events, params.facingMode ?? "back", "CameraView")
    void preview.setFlashMode(params.flashMode ?? "off", false)
    void preview.start()
    return {
      el: preview.el,
      takePhoto: () => preview.takePhoto(),
      setFacingMode: (mode) => preview.setFacing(mode),
      setFlashMode: (mode) => preview.setFlashMode(mode),
      destroy: () => preview.destroy(),
    }
  })

  // The node starts its preview at the end of the task it was made in, on the facing of its first
  // commit (as natively, one turn after the instance): a `facingMode` written by then is the camera
  // it opens; one written later switches it, as `setFacingMode` does.
  registerUICameraNode(host, (events, doc): UICameraNodeHalf => {
    const preview = new CameraPreview(doc, events, "back", "UICameraNode")
    let first: Facing | undefined
    let started = false
    // (a photo asked for before the start waits for it)
    const begun = new Promise<void>((resolve) => queueMicrotask(() => {
      started = true
      preview.setFirstFacing(first ?? "back")
      void preview.start()
      resolve()
    }))
    return {
      el: preview.el,
      takePhoto: async () => { await begun; return preview.takePhoto() },
      setFacingMode: (mode) => {
        if (!started) { first = mode; return }
        return begun.then(() => preview.setFacing(mode ?? "back"))
      },
      setFlashMode: (mode) => preview.setFlashMode(mode ?? "off"),
      destroy: () => preview.destroy(),
    }
  })
}

// ScreenRecorder — a video of the app's screen, to a file.
//
// Hand-written over the generated wire (screen-recorder.gen.ts) for what a host WITHOUT the service
// answers — the web, the desktop, the headless renderer, a shell built without the plugin:
// `supported` is false, start() rejects "unavailable" before the host is touched, stop() rejects
// "notRecording", cancel() does nothing. The screen is one, so the recorder is one: an object, not
// a class.

import { ScreenRecorderBase, supports } from "./screen-recorder.gen"
import type { ScreenRecordOptions, ScreenRecording, ScreenRecordingEndReason } from "../contract"

export type { ScreenRecordOptions, ScreenRecording, ScreenRecordingEndReason }

/**
 * Records the app's screen to a video file — a clip of a game to share, a bug to show:
 *
 * ```ts
 * await ScreenRecorder.start({ maxDuration: 30_000 })   // the system asks the user
 * const { file } = await ScreenRecorder.stop()
 * share(file)
 * ```
 *
 * The picture alone; `audio: true` adds the app's own sound (never the microphone) — on Android 10+,
 * which asks for the microphone permission for it. Android asks before every recording.
 */
// PURE IIFE so an app that never names ScreenRecorder carries none of the plugin.
export const ScreenRecorder: {
  /** Whether this host registered the "screenRecorder" service: false on the web, on the desktop, in
   *  headless runs and in a shell built without the plugin. */
  readonly supported: boolean
  /** Ask the user — the system's own dialog — and start recording; resolves once it records. Stops
   *  on its own after `maxDuration` ms, a minute by default (`onEnded`). `audio: true` records the app's
   *  sound too; Android asks for the microphone permission then. Rejects "denied" (the user
   *  refused either), "busy" (a recording is there already), "unavailable" (no service on this host, or the
   *  system does not record now), "failed". */
  start(options?: ScreenRecordOptions): Promise<void>
  /** Stop and get the video: `file` (an MP4), `mimeType`, `duration` in seconds. Works after the
   *  recording stopped on its own too. Rejects "notRecording", or "failed" when nothing was encoded. */
  stop(): Promise<ScreenRecording>
  /** Stop and discard; nothing happens without a recording. Never rejects. */
  cancel(): Promise<void>
  /** The recording stopped on its own: its limit ("maxDuration"), the app left the screen or
   *  the system stopped it ("interrupted"), the recorder ("failed"). What was recorded waits for `stop()`. Returns a
   *  function that stops listening. */
  onEnded(listener: (event: { reason: ScreenRecordingEndReason }) => void): () => void
} = /*#__PURE__*/ (() => {
  let client: ScreenRecorderBase | null = null
  const service = (): ScreenRecorderBase => client ??= new ScreenRecorderBase()

  const recorder = {
    async start(options?: ScreenRecordOptions): Promise<void> {
      if (!supports()) throw new Error("unavailable")
      await service().start(options)
    },
    async stop(): Promise<ScreenRecording> {
      if (!client) throw new Error("notRecording")
      return await client.stop()
    },
    async cancel(): Promise<void> {
      await client?.cancel()
    },
    onEnded(listener: (event: { reason: ScreenRecordingEndReason }) => void): () => void {
      if (!supports()) return () => {}
      const s = service()
      s.on("ended", listener)
      return () => { s.off("ended", listener) }
    },
  }
  Object.defineProperty(recorder, "supported", { get: (): boolean => supports() })
  return recorder as any
})()

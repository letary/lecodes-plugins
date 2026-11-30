// Integrity — proof for the app's server that a request comes from this app on a genuine device.
//
// Hand-written over the generated wire (integrity.gen.ts) for what a host WITHOUT the service
// answers — the web player, Web Lite, the headless renderer, the LeCodes viewer, a shell built
// without the plugin: `supported` is false, keyId() resolves null, register() rejects
// "unavailable" and sign() "unregistered" — the codes the app already handles for a device that
// cannot attest — before the host is touched. An app sends its request unsigned there, and its
// server decides what an unsigned request is worth.
//
// The usual shape, once per installation and then per request:
//
//   if (await Integrity.keyId() === null) {
//     const { challenge } = await api.integrityChallenge()
//     await api.integrityRegister(await Integrity.register(challenge))
//   }
//   const payload = JSON.stringify({ action: "vote", id, at: Date.now() })
//   await api.vote(payload, await Integrity.sign(payload))
//
// The server's half is the `lecodes-integrity` package.

import { IntegrityBase, supports } from "./integrity.gen"
import type { IntegrityOptions, IntegrityPlatform, IntegrityRegistration, IntegritySignature } from "../contract"

export type { IntegrityOptions, IntegrityPlatform, IntegrityRegistration, IntegritySignature }

/**
 * A hardware key of this installation that the platform vouches for (App Attest on iOS, Play
 * Integrity over an Android Keystore key), and its signatures. `Integrity.supported` reports
 * whether this host registered the service.
 */
// PURE IIFE so an app that never names Integrity carries none of the plugin.
export const Integrity: {
  /** Whether this host registered the "integrity" service: false on the web, in the LeCodes viewer,
   *  in the headless renderer and in a shell built without the plugin. */
  readonly supported: boolean
  /** The id of this installation's key; null when it has none — never registered, the key was
   *  lost, or the host has no such service. Never rejects. */
  keyId(): Promise<string | null>
  /** Make this installation's key and have the platform vouch for it, for `challenge` — a text the
   *  app's server issued for this one registration. Needs the network; takes seconds. Send the
   *  result to the server as it is. A second call REPLACES the key. Rejects "unavailable" (the
   *  device cannot attest — the simulator, no Google Play services, a host without the service —
   *  or the platform's servers cannot be reached: try later), "failed" (the platform refused). */
  register(challenge: string, options?: IntegrityOptions): Promise<IntegrityRegistration>
  /** Sign `payload` — the exact text the server will check — with the installation's key. No
   *  network. Rejects "unregistered" (no key: register() first), "failed". */
  sign(payload: string): Promise<IntegritySignature>
} = /*#__PURE__*/ (() => {
  let client: IntegrityBase | null = null
  const service = (): IntegrityBase => client ??= new IntegrityBase()

  const integrity = {
    async keyId(): Promise<string | null> {
      if (!supports()) return null
      return await service().keyId()
    },

    async register(challenge: string, options?: IntegrityOptions): Promise<IntegrityRegistration> {
      if (typeof challenge !== "string" || challenge === "") {
        throw new Error("Integrity.register: a challenge is required — the text the server issued")
      }
      const project = options?.cloudProjectNumber
      if (project !== undefined && !/^\d+$/.test(project)) {
        throw new Error("Integrity.register: cloudProjectNumber is the project's number, in digits")
      }
      if (!supports()) throw new Error("unavailable")
      return await service().register(challenge, project === undefined ? undefined : { cloudProjectNumber: project })
    },

    async sign(payload: string): Promise<IntegritySignature> {
      if (typeof payload !== "string") throw new Error("Integrity.sign: the payload is a text")
      if (!supports()) throw new Error("unregistered")
      return await service().sign(payload)
    },
  }
  Object.defineProperty(integrity, "supported", { get: (): boolean => supports() })
  return integrity as any
})()

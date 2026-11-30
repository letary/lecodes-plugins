// integrity — proof, for the app's own server, that a request comes from this app on a genuine
// device and not from a script that read the app's bundle.
//
// The installation holds a KEY in the device's hardware: the Secure Enclave on iOS (App Attest,
// DCAppAttestService), the Android Keystore. register() makes it and has the platform vouch for it
// — Apple signs an attestation of the key; Google answers for a Play Integrity token that names
// it. The app sends what register() gave to its server, which checks it (the `lecodes-integrity`
// package) and keeps the key's public half. From then on sign() signs a request's text with the
// key, with a counter that only grows: the server checks that alone, asking nobody.
//
// Nothing here identifies the device or the person: the key is random, made by this installation,
// gone with it (a reinstall registers a new one). What a pass means is "the real app, unmodified,
// on a real device" — the price of a made-up installation becomes a real device.
//
// register() needs the network (Apple's and Google's servers) and takes seconds; it is called
// once, with a challenge the server issued. A second register() REPLACES the key: the first one is
// gone, whatever the server kept of it.
//
// No web half: a page has no hardware key a platform vouches for.

import type { Service } from "lecodes-sdk/plugin"

export type IntegrityPlatform = "ios" | "android"

/** What register() gives: sent to the server as it is. */
export interface IntegrityRegistration {
  platform: IntegrityPlatform
  /** The key's id: what the server files the key under, what a signed request names. iOS: the id
   *  App Attest gave the key. Android: SHA-256 of its public half. Base64. */
  keyId: string
  /** The platform's word for the key. iOS: the attestation object, base64. Android: the Play
   *  Integrity token. */
  proof: string
  /** Android: the key's public half (SPKI, base64). iOS carries it inside the proof. */
  publicKey?: string
}

export interface IntegrityOptions {
  /** Android: the number of the Google Cloud project Play Integrity is asked under. Only for an
   *  app that is not distributed through Google Play alone; an app on Google Play is linked to its
   *  project in the Play Console and needs none. Digits. */
  cloudProjectNumber?: string
}

/** What sign() gives: sent to the server beside the payload. */
export interface IntegritySignature {
  keyId: string
  /** iOS: the assertion object, base64. Android: a 4-byte counter and the signature, base64. */
  signature: string
}

export interface IntegrityParams {}

export interface IntegrityEvents {}

export interface Integrity extends Service<"integrity", IntegrityParams, IntegrityEvents> {
  /** The id of this installation's key, null when it has none yet — register() was never called,
   *  or the key was lost. Never rejects. */
  keyId(): Promise<string | null>
  /** Make this installation's key and have the platform vouch for it, for `challenge` — a text the
   *  server issued for this one registration. Replaces a key the installation had.
   *  `unavailable`: the device cannot attest (the iOS simulator, a device without Google Play
   *  services), or the platform's servers cannot be reached now — try again later. `failed`: the
   *  platform refused (iOS: the app has no App Attest; Android: Play Integrity is not set up for
   *  the app, the app is not the one Google Play knows).
   *  @rejects unavailable failed */
  register(challenge: string, options?: IntegrityOptions): Promise<IntegrityRegistration>
  /** Sign `payload` with the installation's key. No network.
   *  `unregistered`: no key — register() first (also when the system dropped the key: iOS after a
   *  restore from a backup). `failed`: the key could not sign.
   *  @rejects unregistered failed */
  sign(payload: string): Promise<IntegritySignature>
}

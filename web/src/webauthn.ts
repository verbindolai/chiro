// Passkeys in the browser: the server's options carry binary fields as base64url; the
// WebAuthn API takes ArrayBuffers and answers with a PublicKeyCredential, which goes back as JSON
// in the shape of PublicKeyCredential.toJSON(). Written out by hand, since toJSON() and
// parseCreationOptionsFromJSON() are not in every browser yet.

import { api } from './api.ts'

type Json = Record<string, unknown>

function fromB64url(value: string): ArrayBuffer {
  const base64 = value.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (value.length % 4)) % 4)
  const raw = atob(base64)
  const bytes = new Uint8Array(raw.length)
  for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i)
  return bytes.buffer
}

export function toB64url(buffer: ArrayBuffer | null | undefined): string | null {
  if (!buffer) return null
  const bytes = new Uint8Array(buffer)
  let raw = ''
  for (const b of bytes) raw += String.fromCharCode(b)
  return btoa(raw).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

function descriptors(list: unknown): PublicKeyCredentialDescriptor[] {
  return ((list as { type: string; id: string }[] | undefined) ?? []).map((d) => ({
    type: 'public-key',
    id: fromB64url(d.id),
  }))
}

/**
 * What a passkey's extensions answered, for the server: without `prf`. What the PRF extension
 * gives unlocks the vault's key and stays in this browser.
 */
function forServer(results: AuthenticationExtensionsClientOutputs): Json {
  const rest: Json = { ...(results as Json) }
  delete rest.prf
  return rest
}

function assertion(credential: PublicKeyCredential): Json {
  const response = credential.response as AuthenticatorAssertionResponse
  return {
    id: credential.id,
    rawId: toB64url(credential.rawId),
    type: credential.type,
    response: {
      clientDataJSON: toB64url(response.clientDataJSON),
      authenticatorData: toB64url(response.authenticatorData),
      signature: toB64url(response.signature),
      userHandle: toB64url(response.userHandle),
    },
    clientExtensionResults: forServer(credential.getClientExtensionResults()),
    authenticatorAttachment: credential.authenticatorAttachment ?? null,
  }
}

/** The 32 bytes the PRF extension gave for the salt, or null when the passkey or the browser has no PRF. */
function prfSecret(credential: PublicKeyCredential): ArrayBuffer | null {
  const first = credential.getClientExtensionResults().prf?.results?.first
  if (!first) return null
  if (first instanceof ArrayBuffer) return first
  const view = first as ArrayBufferView
  return view.buffer.slice(view.byteOffset, view.byteOffset + view.byteLength) as ArrayBuffer
}

/** Whether this browser can use passkeys here at all. */
export function passkeysAvailable(): string | null {
  if (!window.isSecureContext) return 'This page is not on https: passkeys need chiro’s https address.'
  if (!window.PublicKeyCredential || !navigator.credentials) return 'This browser does not support passkeys.'
  return null
}

/** `navigator.credentials.create()` with the server's options; the new credential as JSON. */
export async function createPasskey(options: Json): Promise<Json> {
  const user = options.user as { id: string; name: string; displayName: string }
  const publicKey: PublicKeyCredentialCreationOptions = {
    ...(options as object),
    challenge: fromB64url(options.challenge as string),
    user: { ...user, id: fromB64url(user.id) },
    excludeCredentials: descriptors(options.excludeCredentials),
  } as PublicKeyCredentialCreationOptions
  const credential = (await navigator.credentials.create({ publicKey })) as PublicKeyCredential | null
  if (!credential) throw new Error('No passkey was made.')
  const response = credential.response as AuthenticatorAttestationResponse
  return {
    id: credential.id,
    rawId: toB64url(credential.rawId),
    type: credential.type,
    response: {
      clientDataJSON: toB64url(response.clientDataJSON),
      attestationObject: toB64url(response.attestationObject),
      transports: typeof response.getTransports === 'function' ? response.getTransports() : [],
    },
    clientExtensionResults: forServer(credential.getClientExtensionResults()),
    authenticatorAttachment: credential.authenticatorAttachment ?? null,
  }
}

/** `navigator.credentials.get()` with the server's options; the assertion as JSON. */
export async function getPasskey(options: Json): Promise<Json> {
  const publicKey: PublicKeyCredentialRequestOptions = {
    ...(options as object),
    challenge: fromB64url(options.challenge as string),
    allowCredentials: descriptors(options.allowCredentials),
  } as PublicKeyCredentialRequestOptions
  const credential = (await navigator.credentials.get({ publicKey })) as PublicKeyCredential | null
  if (!credential) throw new Error('No passkey was used.')
  return assertion(credential)
}

/**
 * The touch chiro asks for before a step that a signed-in browser alone may not take: one more
 * passkey here (`add`), a link that makes one on another device (`link`), or pushes to this browser
 * (`pushes`). Whoever holds a
 * stolen session has no passkey to touch. The answer goes back as the request's `confirm`.
 */
export async function confirmTouch(purpose: 'add' | 'link' | 'pushes'): Promise<Json> {
  const asked = await api.post<{ ceremony: string; publicKey: Json }>('/api/passkeys/confirm/options', { purpose })
  return { ceremony: asked.ceremony, credential: await getPasskey(asked.publicKey) }
}

/**
 * As [getPasskey], and in the same touch the passkey's secret for [salt] (the PRF extension): the
 * assertion goes to the server, the secret does not.
 */
export async function getPasskeyWithSecret(options: Json, salt: Uint8Array<ArrayBuffer>): Promise<{ credential: Json; secret: ArrayBuffer | null }> {
  const publicKey: PublicKeyCredentialRequestOptions = {
    ...(options as object),
    challenge: fromB64url(options.challenge as string),
    allowCredentials: descriptors(options.allowCredentials),
    extensions: { prf: { eval: { first: salt } } },
  } as PublicKeyCredentialRequestOptions
  const credential = (await navigator.credentials.get({ publicKey })) as PublicKeyCredential | null
  if (!credential) throw new Error('No passkey was used.')
  return { credential: assertion(credential), secret: prfSecret(credential) }
}

/**
 * A passkey's secret for [salt], asked by this browser alone: the server takes no part and learns
 * nothing. [credentials] are the passkeys that may answer (their ids, base64url); the answer
 * names the one that did.
 */
export async function passkeySecret(rpId: string, credentials: string[], salt: Uint8Array<ArrayBuffer>): Promise<{ credential: string; secret: ArrayBuffer | null }> {
  const publicKey: PublicKeyCredentialRequestOptions = {
    challenge: crypto.getRandomValues(new Uint8Array(32)),
    rpId,
    allowCredentials: credentials.map((id) => ({ type: 'public-key', id: fromB64url(id) })),
    userVerification: 'required',
    timeout: 120_000,
    extensions: { prf: { eval: { first: salt } } },
  }
  const credential = (await navigator.credentials.get({ publicKey })) as PublicKeyCredential | null
  if (!credential) throw new Error('No passkey was used.')
  return { credential: credential.id, secret: prfSecret(credential) }
}

/** A cancelled or timed-out prompt says so plainly. */
export function passkeyError(error: unknown): string {
  if (error instanceof DOMException && error.name === 'NotAllowedError') {
    return 'The passkey prompt was cancelled or timed out.'
  }
  if (error instanceof DOMException && error.name === 'InvalidStateError') {
    return 'This device holds a passkey for chiro already.'
  }
  if (error instanceof DOMException && error.name === 'SecurityError') {
    return 'The browser refused: open chiro at its https address (CHIRO_PUBLIC_URL).'
  }
  return error instanceof Error ? error.message : String(error)
}

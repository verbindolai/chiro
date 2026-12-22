// The unlocked key of the vault, in this tab's memory and nowhere else: not in storage, not in a
// cookie, not on the server. It is dropped five minutes after its last use, on "Lock", on reload
// and when the tab closes.

import { useSyncExternalStore } from 'react'
import type { EncryptionView } from './types.ts'
import { fromB64url, parseKey, recipientOf, unwrap } from './vaultkey.ts'
import { passkeySecret } from './webauthn.ts'

export const UNLOCK_MINUTES = 5

type Held = { identity: string; recipient: string; until: number }

let held: Held | null = null
let timer: ReturnType<typeof setTimeout> | undefined
const listeners = new Set<() => void>()

function changed() {
  listeners.forEach((listener) => listener())
}

function arm() {
  clearTimeout(timer)
  if (held) timer = setTimeout(lock, Math.max(0, held.until - Date.now()))
}

/** Called when the key is kept or dropped. */
export function onUnlockChange(listener: () => void): () => void {
  listeners.add(listener)
  return () => listeners.delete(listener)
}

/** Whether the key that [recipient] belongs to is held; for showing it, not a use. */
export function isUnlocked(recipient: string | null | undefined): boolean {
  return !!held && held.recipient === recipient && held.until > Date.now()
}

/** The held key for [recipient], and five more minutes for it; null when this tab is locked. */
export function heldKey(recipient: string | null | undefined): string | null {
  if (!isUnlocked(recipient)) return null
  held!.until = Date.now() + UNLOCK_MINUTES * 60_000
  arm()
  return held!.identity
}

/** Keeps [identity] for five minutes after its last use. */
export function keep(identity: string, recipient: string) {
  held = { identity, recipient, until: Date.now() + UNLOCK_MINUTES * 60_000 }
  arm()
  changed()
}

export function lock() {
  clearTimeout(timer)
  if (!held) return
  held = null
  changed()
}

/** The wraps a passkey of this server at this address can open. */
export function wrapsHere(view: EncryptionView) {
  return view.wraps.filter((w) => w.here)
}

/** A touch of one of the passkeys that can unlock: the vault's key out of that passkey's wrap. */
export async function unlockWithPasskey(view: EncryptionView): Promise<string> {
  const wraps = wrapsHere(view)
  if (!view.rpId || !view.recipient || !view.prfSalt || wraps.length === 0) {
    throw new Error('No passkey of this server can unlock. Use the recovery key.')
  }
  const answer = await passkeySecret(
    view.rpId,
    wraps.map((w) => w.credential),
    fromB64url(view.prfSalt),
  )
  const wrap = wraps.find((w) => w.credential === answer.credential)
  if (!wrap) throw new Error('This passkey cannot unlock. Use another, or the recovery key.')
  if (!answer.secret) {
    throw new Error('This passkey gave no key here: this browser or its authenticator lacks the PRF extension. Use the recovery key.')
  }
  return unwrap(wrap, answer.secret, view.prfSalt, view.recipient, wrap.credential)
}

/** The recovery key as typed or pasted: accepted only when it is this vault's. */
export async function unlockWithRecoveryKey(text: string, view: EncryptionView): Promise<string> {
  const identity = parseKey(text)
  if ((await recipientOf(identity)) !== view.recipient) {
    throw new Error('This is a recovery key, but not this vault’s: its public key is another.')
  }
  return identity
}

/** Whether this tab holds the key of [recipient]; changes when it is kept, locked or its time is up. */
export function useUnlocked(recipient: string | null | undefined): boolean {
  return useSyncExternalStore(onUnlockChange, () => isUnlocked(recipient))
}

/** Whether this tab holds a key at all; for showing it. */
export function useAnyUnlocked(): boolean {
  return useSyncExternalStore(onUnlockChange, () => !!held && held.until > Date.now())
}

/** The age file of document [id], as the server has it. */
export async function encryptedFile(id: string): Promise<Uint8Array> {
  const response = await fetch(`/api/documents/${id}/file`, { credentials: 'same-origin', cache: 'no-store' })
  if (!response.ok) throw new Error(`chiro did not send the file (HTTP ${response.status}).`)
  return new Uint8Array(await response.arrayBuffer())
}

/** The name a file had before chiro encrypted it. */
export function plainName(fileName: string): string {
  return fileName.replace(/\.age$/i, '')
}

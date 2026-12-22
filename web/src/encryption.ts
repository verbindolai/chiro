// What the pages about encryption share: its tiers in words, and what went wrong.
import { message } from './api.ts'
import type { EncryptionView } from './types.ts'
import { passkeyError } from './webauthn.ts'

/** The tiers whose documents are encrypted, in words: "Sealed", "Ask and Sealed", "no tier". */
export function tierWords(tiers: { name: string }[]): string {
  const names = tiers.map((t) => t.name)
  if (names.length === 0) return 'no tier'
  return names.length === 1 ? names[0] : `${names.slice(0, -1).join(', ')} and ${names.at(-1)}`
}

/** Why encryption cannot be turned on in this browser now, or null when it can. */
export function cannotTurnOn(view: EncryptionView, passkeys: string | null): string | null {
  if (view.tiers.length === 0) return 'Allow encryption for a tier above and save first.'
  if (!view.rpId) return 'Passkeys need chiro’s https address (CHIRO_PUBLIC_URL): encryption is turned on with one.'
  return passkeys
}

export function failure(e: unknown): string {
  return e instanceof DOMException ? passkeyError(e) : message(e)
}

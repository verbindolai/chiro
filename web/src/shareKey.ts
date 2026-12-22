// Files other apps share with a device that holds offline documents. The service worker encrypts each
// one for the device's share key as it arrives (`seal` in public/sw.js), which needs no passkey. The
// key's private half is wrapped with the offline copy's own key, so only the unlocked copy opens them.

import type { OpenCopy } from './offlineStore.ts'
import { replaceShareKey, shareKeyRecord, type SealedFile, type ShareKey } from './shared.ts'

type Opened = { id: string; key: CryptoKey }
type About = { name: string; type: string; size: number }

/** The worker's names and sizes. */
const SEAL = 'chiro shared file v1'
const PIECE = 4 * 1024 * 1024
const TAG = 16

/** The device's share key, opened with [copy]; made if there is none yet, or one another copy left. */
export function shareKey(copy: OpenCopy): Promise<Opened> {
  return navigator.locks.request('chiro-share-key', async () => {
    const stored = await shareKeyRecord()
    const key = stored && (await copy.openShareKey(stored))
    if (key) return { id: stored.id, key }
    const made: ShareKey = await copy.newShareKey()
    const opened = await copy.openShareKey(made)
    if (!opened) throw new Error('This browser can’t encrypt shared files.')
    await replaceShareKey(made)
    return { id: made.id, key: opened }
  })
}

const utf8 = (text: string) => new TextEncoder().encode(text)

/** Decrypts the parts of one shared file. */
async function opener({ id, key }: Opened, origin: string, { id: file, sealed }: SealedFile) {
  if (sealed.key !== id) throw new Error('This file was shared for another key.')
  const theirs = await crypto.subtle.importKey('raw', sealed.publicKey, { name: 'ECDH', namedCurve: 'P-256' }, false, [])
  const base = await crypto.subtle.importKey('raw', await crypto.subtle.deriveBits({ name: 'ECDH', public: theirs }, key, 256), 'HKDF', false, ['deriveKey'])
  const aes = await crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt: sealed.publicKey, info: utf8(SEAL) }, base, { name: 'AES-GCM', length: 256 }, false, ['decrypt'],
  )
  return (part: number, index: number, cipher: ArrayBuffer) => {
    const iv = new Uint8Array(12)
    iv[0] = part
    new DataView(iv.buffer).setUint32(8, index)
    return crypto.subtle.decrypt({ name: 'AES-GCM', iv, additionalData: utf8(JSON.stringify([SEAL, origin, id, file])) }, aes, cipher)
  }
}

export async function sharedAbout(key: Opened, origin: string, file: SealedFile): Promise<About> {
  const decrypt = await opener(key, origin, file)
  return JSON.parse(new TextDecoder().decode(await decrypt(0, 0, file.sealed.about))) as About
}

/** The file itself, in memory only. */
export async function sharedContent(key: Opened, origin: string, file: SealedFile): Promise<ArrayBuffer> {
  const decrypt = await opener(key, origin, file)
  const { size } = await sharedAbout(key, origin, file)
  const { content } = file.sealed
  const plain = new Uint8Array(size)
  try {
    let filled = 0
    for (let index = 0, at = 0; at < content.size; index++, at += PIECE + TAG) {
      const last = at + PIECE + TAG >= content.size
      const piece = new Uint8Array(await decrypt(last ? 2 : 1, index, await content.slice(at, at + PIECE + TAG).arrayBuffer()))
      plain.set(piece, filled)
      filled += piece.length
      piece.fill(0)
    }
    if (filled !== size) throw new Error('incomplete')
    return plain.buffer
  } catch {
    plain.fill(0)
    throw new Error('This shared file is damaged. Share it again.')
  }
}

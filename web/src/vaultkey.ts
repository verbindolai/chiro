// The vault's key, in the browser only: an age identity (X25519). The server holds its public
// key and encrypts documents of the last tier to it; nothing on the server opens them. This file
// makes the key, writes it as the recovery key (24 words, and the line the `age` tool reads),
// wraps it for a passkey and decrypts with it. Nothing here talks to the server.

import { bech32 } from '@scure/base'
import { entropyToMnemonic, mnemonicToEntropy } from '@scure/bip39'
import { wordlist } from '@scure/bip39/wordlists/english.js'
import { Decrypter, identityToRecipient } from 'age-encryption'

const PREFIX = 'age-secret-key-'
const WORDS = 24

/** What a wrapped key is derived for: a change of the scheme changes this, and old wraps stop opening. */
const WRAP_INFO = 'chiro encryption wrap v1'

const utf8 = (text: string) => new TextEncoder().encode(text)

export function toB64url(bytes: Uint8Array): string {
  let raw = ''
  for (const b of bytes) raw += String.fromCharCode(b)
  return btoa(raw).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

export function fromB64url(value: string): Uint8Array<ArrayBuffer> {
  const base64 = value.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (value.length % 4)) % 4)
  const raw = atob(base64)
  const bytes = new Uint8Array(raw.length)
  for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i)
  return bytes
}

/** The key's 32 bytes; refuses anything that is not an age X25519 identity. */
function bytesOf(identity: string): Uint8Array {
  let decoded: { prefix: string; bytes: Uint8Array }
  try {
    decoded = bech32.decodeToBytes(identity.trim().toLowerCase() as `${string}1${string}`)
  } catch {
    throw new Error('This is not an age key: a letter is wrong or missing.')
  }
  if (decoded.prefix !== PREFIX || decoded.bytes.length !== 32) throw new Error('This is not an age key (AGE-SECRET-KEY-1…).')
  return decoded.bytes
}

export function identityOf(bytes: Uint8Array): string {
  return bech32.encodeFromBytes(PREFIX, bytes).toUpperCase()
}

/** A new key: 32 random bytes, as the line `AGE-SECRET-KEY-1…`. */
export function newIdentity(): string {
  return identityOf(crypto.getRandomValues(new Uint8Array(32)))
}

/** The public key (`age1…`) documents are encrypted to. */
export function recipientOf(identity: string): Promise<string> {
  return identityToRecipient(identity)
}

/** The key as its 24 words. */
export function wordsOf(identity: string): string[] {
  return entropyToMnemonic(bytesOf(identity), wordlist).split(' ')
}

/**
 * The key from what the owner typed or pasted: the `AGE-SECRET-KEY-1…` line (alone or in the
 * downloaded file, whose other lines are comments), or the 24 words, numbered or not.
 */
export function parseKey(text: string): string {
  const line = text
    .split(/\r?\n/)
    .map((l) => l.trim())
    .find((l) => /^AGE-SECRET-KEY-1/i.test(l))
  if (line) return identityOf(bytesOf(line))
  const words = text
    .toLowerCase()
    .split(/[^a-z]+/)
    .filter(Boolean)
  if (words.length === 0) throw new Error('Enter the 24 words, or the line that starts with AGE-SECRET-KEY-1.')
  const unknown = words.find((w) => !wordlist.includes(w))
  if (unknown) throw new Error(`“${unknown}” is not one of the recovery key’s words.`)
  if (words.length !== WORDS) throw new Error(`The recovery key has ${WORDS} words; these are ${words.length}.`)
  try {
    return identityOf(mnemonicToEntropy(words.join(' '), wordlist))
  } catch {
    throw new Error('These 24 words are not a recovery key: one is wrong, or they are out of order.')
  }
}

/**
 * The recovery key as a file: the `age` tool reads it as it is (`age -d -i chiro-recovery-key.txt`),
 * since every line but the key is a comment.
 */
export function keyFile(identity: string, recipient: string, date: string): string {
  const words = wordsOf(identity)
  const rows: string[] = []
  for (let i = 0; i < words.length; i += 4) {
    rows.push(
      '#   ' +
        words
          .slice(i, i + 4)
          .map((w, j) => `${String(i + j + 1).padStart(2)} ${w.padEnd(9)}`)
          .join(' ')
          .trimEnd(),
    )
  }
  return [
    '# chiro recovery key',
    '#',
    '# It opens every encrypted document of this vault, with or without chiro:',
    '#   age -d -i chiro-recovery-key.txt -o letter.pdf letter.pdf.age',
    '# Whoever has it reads them all. Keep it off the server: printed, or in a password manager.',
    '#',
    `# created: ${date}`,
    `# public key: ${recipient}`,
    '#',
    '# The same key as 24 words:',
    ...rows,
    identity,
    '',
  ].join('\n')
}

/** [count] different word numbers (from 1), in order: the ones the check asks for. */
export function askedWords(count: number, random: (max: number) => number = randomBelow): number[] {
  const picked = new Set<number>()
  while (picked.size < count) picked.add(random(WORDS) + 1)
  return [...picked].sort((a, b) => a - b)
}

function randomBelow(max: number): number {
  // Rejection sampling: no number is likelier than another.
  const limit = Math.floor(0x100000000 / max) * max
  const box = new Uint32Array(1)
  do crypto.getRandomValues(box)
  while (box[0] >= limit)
  return box[0] % max
}

export async function wrappingKey(secret: BufferSource, salt: Uint8Array<ArrayBuffer>, purpose = WRAP_INFO): Promise<CryptoKey> {
  const base = await crypto.subtle.importKey('raw', secret, 'HKDF', false, ['deriveKey'])
  return crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt, info: utf8(purpose) },
    base,
    { name: 'AES-GCM', length: 256 },
    false,
    ['encrypt', 'decrypt'],
  )
}

/** A wrap belongs to one vault key and one passkey: moved to another, it does not open. */
function wrapContext(recipient: string, credential: string): Uint8Array<ArrayBuffer> {
  return utf8(`chiro:wrap:v1:${recipient}:${credential}`)
}

export type Wrapped = { nonce: string; wrapped: string }

/**
 * The key, encrypted so that only [secret] opens it: what a passkey's PRF extension gives for the
 * vault's [salt]. AES-256-GCM under a key HKDF-SHA-256 derives from the secret.
 */
export async function wrap(identity: string, secret: BufferSource, salt: string, recipient: string, credential: string): Promise<Wrapped> {
  const key = await wrappingKey(secret, fromB64url(salt))
  const nonce = crypto.getRandomValues(new Uint8Array(12))
  const sealed = await crypto.subtle.encrypt(
    { name: 'AES-GCM', iv: nonce, additionalData: wrapContext(recipient, credential) },
    key,
    utf8(identity),
  )
  return { nonce: toB64url(nonce), wrapped: toB64url(new Uint8Array(sealed)) }
}

/** The key out of a wrap, or an error when [secret] is not the one it was wrapped with. */
export async function unwrap(wrapped: Wrapped, secret: BufferSource, salt: string, recipient: string, credential: string): Promise<string> {
  const key = await wrappingKey(secret, fromB64url(salt))
  let plain: ArrayBuffer
  try {
    plain = await crypto.subtle.decrypt(
      { name: 'AES-GCM', iv: fromB64url(wrapped.nonce), additionalData: wrapContext(recipient, credential) },
      key,
      fromB64url(wrapped.wrapped),
    )
  } catch {
    throw new Error('This passkey does not open the vault’s key.')
  }
  const identity = identityOf(bytesOf(new TextDecoder().decode(plain)))
  if ((await recipientOf(identity)) !== recipient) throw new Error('This passkey holds the key of another vault.')
  return identity
}

/** An age file's content. Throws when the key is not the one the file was encrypted to. */
export async function decrypt(file: Uint8Array, identity: string): Promise<Uint8Array> {
  const decrypter = new Decrypter()
  decrypter.addIdentity(identity)
  try {
    return await decrypter.decrypt(file)
  } catch (e) {
    throw new Error(`The key does not open this file (${e instanceof Error ? e.message : String(e)}).`)
  }
}

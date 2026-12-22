// A device's offline copy, unlocked: its catalog in memory, its files opened one at a time. A random
// key of this installation protects both. The passkey's PRF wraps that key (AES-256-GCM under HKDF);
// the catalog is one AES-256-GCM record bound to this origin, vault and installation; a file is an
// age file for that key, and the catalog names its object, version and size, so a swapped, older or
// cut object never opens as the document. This file never sees the server.

import { Decrypter, Encrypter } from 'age-encryption'
import type { Bytes, Disk, Head } from './offlineDisk.ts'
import type { Scope } from './deviceMirrors.ts'
import type { ShareKey } from './shared.ts'
import { decrypt, fromB64url, identityOf, recipientOf, unwrap, wrappingKey, type Wrapped } from './vaultkey.ts'

const PURPOSE = 'chiro offline copy v1'
const SHARE_CURVE = { name: 'ECDH', namedCurve: 'P-256' }

/** A document as the server's manifest has it. */
export type OfflineDocument = {
  id: string
  title: string
  folder: string
  fileName: string
  date?: string | null
  correspondent?: string | null
  type?: string | null
  tags?: string[]
  tier: string
  media: string
  size: number
  sha256?: string | null
  notes?: string | null
  /** The file is encrypted for the vault's key too: opening it asks for the passkey again. */
  encrypted?: boolean
}

/** The vault's key, wrapped for each passkey that can unlock it. */
export type VaultKey = { recipient: string; prfSalt: string; wraps: (Wrapped & { credential: string; rp: string })[] }

export type StoredFile = { object: string; sha256: string; size: number }
/** … and the file this device holds for it, which may be an earlier version until the next one is here. */
export type Entry = OfflineDocument & { file?: StoredFile }

export type Catalog = {
  /** The manifest these documents come from. */
  generation: string
  version: number
  scope: Scope | null
  tiers: { id: string; name: string }[]
  unavailable: number
  documents: Entry[]
  key?: VaultKey | null
  /** Every file of [generation] is here and was checked. */
  complete: boolean
  /** When that was last so, for any generation. */
  synced: string | null
}

const EMPTY: Catalog = { generation: '', version: 0, scope: null, tiers: [], unavailable: 0, documents: [], complete: false, synced: null }

const random = (length: number): Bytes => crypto.getRandomValues(new Uint8Array(length))
const utf8 = (text: string): Bytes => new TextEncoder().encode(text)

function gcm(origin: string, head: Pick<Head, 'id' | 'vault' | 'credential'>, part: 'wrap' | 'catalog' | 'shares', iv: Bytes) {
  return { name: 'AES-GCM', iv, additionalData: utf8(JSON.stringify([PURPOSE, origin, head.vault, head.id, head.credential, part])) }
}

/** The installation's key as the three it is used as: for the catalog, for the files, and to wrap the share key. */
async function keysOf(raw: Bytes) {
  const base = await crypto.subtle.importKey('raw', raw, 'HKDF', false, ['deriveKey'])
  const catalog = await crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt: new Uint8Array(32), info: utf8(PURPOSE + ' catalog') },
    base,
    { name: 'AES-GCM', length: 256 },
    false,
    ['encrypt', 'decrypt'],
  )
  const shares = await crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt: new Uint8Array(32), info: utf8(PURPOSE + ' shares') },
    base,
    { name: 'AES-GCM', length: 256 },
    false,
    ['wrapKey', 'unwrapKey'],
  )
  return { catalog, shares, identity: identityOf(raw) }
}

type Keys = Awaited<ReturnType<typeof keysOf>>

const wipe = (buffer: ArrayBuffer) => new Uint8Array(buffer).fill(0)

/** A new copy without documents. [secret] is the passkey's for [setup]'s salt, and is wiped. */
export async function createCopy(
  disk: Disk,
  origin: string,
  setup: Pick<Head, 'id' | 'vault' | 'rpId' | 'credential' | 'salt'>,
  secret: ArrayBuffer,
): Promise<OpenCopy> {
  const raw = random(32)
  try {
    const wrapIv = random(12)
    const wrapped = await crypto.subtle.encrypt(gcm(origin, setup, 'wrap', wrapIv), await wrappingKey(secret, setup.salt, PURPOSE), raw)
    const keys = await keysOf(raw)
    const catalogIv = random(12)
    const catalog = await crypto.subtle.encrypt(gcm(origin, setup, 'catalog', catalogIv), keys.catalog, utf8(JSON.stringify(EMPTY)))
    const head: Head = { ...setup, format: 1, wrapIv, wrapped, catalogIv, catalog }
    // What an interrupted removal left has no key any more, and what another registration of this
    // browser left has nobody who syncs or removes it.
    if ((await disk.head())?.id !== setup.id) {
      await disk.drop()
      await disk.clear()
    }
    await disk.save(head, true)
    return new OpenCopy(disk, origin, head, keys, EMPTY)
  } finally {
    raw.fill(0)
    wipe(secret)
  }
}

/** Opens the copy with the passkey's secret for its salt, which is wiped. */
export async function openCopy(disk: Disk, origin: string, secret: ArrayBuffer): Promise<OpenCopy> {
  try {
    const head = await disk.head()
    if (!head) throw new Error('Nothing is stored on this device.')
    if (head.format !== 1) throw new Error('Another version of chiro stored these documents. Remove them and set this device up again.')
    let raw: ArrayBuffer
    try {
      raw = await crypto.subtle.decrypt(gcm(origin, head, 'wrap', head.wrapIv), await wrappingKey(secret, head.salt, PURPOSE), head.wrapped)
    } catch {
      throw new Error('This passkey does not open the documents on this device.')
    }
    try {
      const keys = await keysOf(new Uint8Array(raw))
      return new OpenCopy(disk, origin, head, keys, await readCatalog(origin, head, keys))
    } finally {
      wipe(raw)
    }
  } finally {
    wipe(secret)
  }
}

async function readCatalog(origin: string, head: Head, keys: Keys): Promise<Catalog> {
  try {
    const plain = await crypto.subtle.decrypt(gcm(origin, head, 'catalog', head.catalogIv), keys.catalog, head.catalog)
    return JSON.parse(new TextDecoder().decode(plain)) as Catalog
  } catch {
    throw new Error('The catalog on this device is damaged. Remove the offline data and set this device up again.')
  }
}

export class LockedError extends Error {
  constructor() {
    super('The offline documents are locked.')
  }
}

export class OpenCopy {
  private readonly disk: Disk
  private readonly origin: string
  private head: Head
  private keys: Keys | null
  private shown: Catalog

  constructor(disk: Disk, origin: string, head: Head, keys: Keys, catalog: Catalog) {
    this.disk = disk
    this.origin = origin
    this.head = head
    this.keys = keys
    this.shown = catalog
  }

  get id() {
    return this.head.id
  }

  get vault() {
    return this.head.vault
  }

  get catalog() {
    return this.shown
  }

  get rpId() {
    return this.head.rpId
  }

  get credential() {
    return this.head.credential
  }

  get closed() {
    return !this.keys
  }

  /** Drops the key and the catalog. What was on its way ends with a [LockedError]. */
  close() {
    this.keys = null
    this.shown = EMPTY
  }

  private open(): Keys {
    if (!this.keys) throw new LockedError()
    return this.keys
  }

  /** Makes [next] the catalog, at once and as a whole. */
  async commit(next: Catalog) {
    const keys = this.open()
    const catalogIv = random(12)
    const catalog = await crypto.subtle.encrypt(gcm(this.origin, this.head, 'catalog', catalogIv), keys.catalog, utf8(JSON.stringify(next)))
    this.open()
    const head = { ...this.head, catalogIv, catalog }
    await this.disk.save(head)
    this.open()
    this.head = head
    this.shown = next
  }

  /** The catalog as another tab left it. */
  async reload() {
    const head = await this.disk.head()
    if (head?.id !== this.id) return this.close()
    const catalog = await readCatalog(this.origin, head, this.open())
    this.open()
    this.head = head
    this.shown = catalog
  }

  /** A new key for files other apps share, its private half wrapped with this copy's key. */
  async newShareKey(): Promise<ShareKey> {
    const pair = await crypto.subtle.generateKey(SHARE_CURVE, true, ['deriveBits'])
    const iv = random(12)
    const wrapped = await crypto.subtle.wrapKey('pkcs8', pair.privateKey, this.open().shares, gcm(this.origin, this.head, 'shares', iv))
    return { id: crypto.randomUUID(), publicKey: await crypto.subtle.exportKey('raw', pair.publicKey), iv, wrapped }
  }

  /** The private half of [key]; undefined for one that another copy's key wrapped. */
  async openShareKey({ iv, wrapped }: ShareKey): Promise<CryptoKey | undefined> {
    const { shares } = this.open()
    const key = await crypto.subtle
      .unwrapKey('pkcs8', wrapped, shares, gcm(this.origin, this.head, 'shares', iv), SHARE_CURVE, false, ['deriveBits'])
      .catch(() => undefined)
    this.open()
    return key
  }

  objects() {
    return this.disk.names(this.id)
  }

  /** Encrypts [content] into a new object, piece by piece, and gives its name. A failure leaves none. */
  async put(content: ReadableStream<Uint8Array>): Promise<string> {
    const name = crypto.randomUUID()
    try {
      const encrypter = new Encrypter()
      encrypter.addRecipient(await recipientOf(this.open().identity))
      await this.disk.write(this.id, name, await encrypter.encrypt(content))
      this.open()
      return name
    } catch (e) {
      await this.disk.remove(this.id, name).catch(() => undefined)
      throw e
    }
  }

  remove(name: string) {
    return this.disk.remove(this.id, name)
  }

  /** Removes the objects the catalog does not name: replaced, excluded or left by an interruption. */
  async collect() {
    const used = new Set(this.shown.documents.map((d) => d.file?.object))
    this.open()
    for (const name of await this.objects()) if (!used.has(name)) await this.remove(name)
  }

  /** A stored file, decrypted in memory and checked against the version the catalog names. */
  async read(file: StoredFile): Promise<Bytes> {
    const decrypter = new Decrypter()
    decrypter.addIdentity(this.open().identity)
    const plain = new Uint8Array(file.size)
    let filled = 0
    let ok = false
    try {
      try {
        const reader = (await decrypter.decrypt(await this.disk.read(this.id, file.object))).getReader()
        for (;;) {
          const { done, value } = await reader.read()
          if (done) break
          // Longer than the version it should be: refused below, without growing.
          if (filled + value.length <= plain.length) plain.set(value, filled)
          filled += value.length
          value.fill(0)
        }
        ok = filled === file.size && (await sha256(plain)) === file.sha256
      } catch {
        ok = false
      }
      this.open()
      if (!ok) throw new DamagedError()
      return plain
    } catch (e) {
      plain.fill(0)
      throw e
    }
  }
}

/** Asks a passkey for its secret for a salt, as `passkeySecret` does. */
export type AskPasskey = (rpId: string, credentials: string[], salt: Uint8Array<ArrayBuffer>) => Promise<{ credential: string; secret: ArrayBuffer | null }>

/**
 * An encrypted document's file, opened with one more touch: the passkey's secret for the vault's salt
 * unwraps the vault's key, which is used for this file and not kept.
 */
export async function readEncrypted(copy: OpenCopy, file: StoredFile, ask: AskPasskey): Promise<Bytes> {
  const { key } = copy.catalog
  const here = key?.wraps.filter((w) => w.rp === copy.rpId) ?? []
  // The passkey that opened the copy, if it can; else another of the owner's that does.
  const own = here.filter((w) => w.credential === copy.credential)
  const wraps = own.length ? own : here
  if (!key || wraps.length === 0) {
    throw new Error('Your passkey can’t open encrypted documents yet. When you are online, allow it under Encryption, then sync.')
  }
  // First, while the browser still counts the tap.
  const { credential, secret } = await ask(copy.rpId, wraps.map((w) => w.credential), fromB64url(key.prfSalt))
  try {
    const wrap = wraps.find((w) => w.credential === credential)
    if (!wrap || !secret) throw new Error('This passkey can’t open encrypted documents here.')
    const identity = await unwrap(wrap, secret, key.prfSalt, key.recipient, credential)
    const cipher = await copy.read(file)
    const plain = (await decrypt(cipher, identity)) as Bytes
    if (copy.closed) {
      plain.fill(0)
      throw new LockedError()
    }
    return plain
  } finally {
    if (secret) wipe(secret)
  }
}

export class DamagedError extends Error {
  constructor() {
    super('The copy on this device is damaged or missing. The next sync fetches it again.')
  }
}

async function sha256(bytes: Bytes): Promise<string> {
  return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)), (b) => b.toString(16).padStart(2, '0')).join('')
}

/** What a narrower selection leaves, before the server is asked: nothing it excludes shows again. */
export function narrowed(catalog: Catalog, scope: Scope): Catalog {
  const limit = catalog.tiers.findIndex((t) => t.id === scope.tierLimit)
  // A limit this catalog does not know is above its own: all its tiers stay.
  const upTo = limit < 0 ? catalog.tiers : catalog.tiers.slice(0, limit + 1)
  const tiers = upTo.filter((t) => !scope.tiers || scope.tiers.includes(t.id))
  const documents = catalog.documents
    .filter((d) => scope.areas.includes(d.folder.slice(0, 5)) && tiers.some((t) => t.id === d.tier))
    .map((d) => (scope.originals ? d : { ...d, file: undefined, sha256: undefined, notes: undefined }))
  return { ...catalog, generation: '', scope, tiers, documents, complete: false }
}

/** The images an <img> can show from memory. */
export const IMAGE_TYPES: Record<string, string> = { png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', gif: 'image/gif', webp: 'image/webp', bmp: 'image/bmp' }

export const extension = (name: string) => (name.includes('.') ? name.split('.').pop()!.toLowerCase() : '')

/**
 * What this device can do with a document now: open it, open an earlier version, or neither: its file
 * is not here (`missing`), or it is and the app has no viewer for it (`unsupported`).
 */
export function availability(d: Entry): 'ready' | 'stale' | 'missing' | 'unsupported' {
  if (!d.file) return 'missing'
  if (!['pdf', 'markdown', 'text'].includes(d.media) && !(d.media === 'image' && extension(d.fileName) in IMAGE_TYPES)) return 'unsupported'
  return d.file.sha256 === d.sha256 ? 'ready' : 'stale'
}

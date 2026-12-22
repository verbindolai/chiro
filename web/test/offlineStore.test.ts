// The encrypted copy and its sync against a server and a storage in memory. Run with `pnpm test`.
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { test } from 'node:test'
import type { Disk, Head } from '../src/offlineDisk.ts'
import { Encrypter } from 'age-encryption'
import { availability, createCopy, narrowed, openCopy, readEncrypted, type AskPasskey, type OfflineDocument, type OpenCopy, type VaultKey } from '../src/offlineStore.ts'
import { SyncError, synchronize, type Manifest, type Remote } from '../src/offlineSync.ts'
import { fromB64url, newIdentity, recipientOf, toB64url, wrap } from '../src/vaultkey.ts'

const origin = 'https://example.invalid'
const random = () => crypto.getRandomValues(new Uint8Array(32))
const text = (value: string) => new TextEncoder().encode(value)
const hash = (value: Uint8Array) => createHash('sha256').update(value).digest('hex')

class MemoryDisk implements Disk {
  record: Head | undefined
  objects = new Map<string, Uint8Array>()
  /** Set to fail the next writes. */
  full = false
  async head() { return structuredClone(this.record) }
  async save(head: Head, create = false) {
    if (create ? this.record : this.record?.id !== head.id) throw new Error('changed elsewhere')
    this.record = structuredClone(head)
  }
  async drop() { this.record = undefined }
  async names() { return [...this.objects.keys()] }
  async write(_: string, name: string, content: ReadableStream<Uint8Array>) {
    if (this.full) throw new DOMException('full', 'QuotaExceededError')
    this.objects.set(name, new Uint8Array(await new Response(content as ReadableStream<Uint8Array<ArrayBuffer>>).arrayBuffer()))
  }
  async read(_: string, name: string) {
    const found = this.objects.get(name)
    if (!found) throw new Error('missing')
    return new Blob([found.slice()]).stream()
  }
  async remove(_: string, name: string) { this.objects.delete(name) }
  async clear() { this.objects.clear() }
}

class Server implements Remote {
  files = new Map<string, Uint8Array>()
  documents: OfflineDocument[] = []
  key: VaultKey | null = null
  scope = { areas: ['10-19', '20-29'], tierLimit: 'redacted', originals: true }
  version = 1
  vault = 'vault'
  fetched: string[] = []
  acknowledged: string[] = []
  onFile: (id: string) => void = () => {}

  add(id: string, content: string, over: Partial<OfflineDocument> = {}) {
    this.files.set(id, text(content))
    this.documents = [...this.documents.filter((d) => d.id !== id), {
      id, title: 'Title ' + id, folder: '10-19 Home/11 Flat', fileName: id + '.txt', tier: 'open', media: 'text',
      size: text(content).length, sha256: hash(text(content)), notes: 'note ' + id, ...over,
    }]
  }
  remove(id: string) { this.documents = this.documents.filter((d) => d.id !== id) }
  current(): Manifest {
    const body = {
      vault: this.vault, version: this.version, scope: this.scope, unavailable: 0,
      tiers: [{ id: 'open', name: 'Open' }, { id: 'redacted', name: 'Redacted' }], documents: this.documents, key: this.key,
    }
    return structuredClone({ ...body, generation: hash(text(JSON.stringify(body))) })
  }
  async manifest(known?: string) {
    const now = this.current()
    return known === now.generation ? { generation: known, unchanged: true as const } : now
  }
  async file(d: OfflineDocument) {
    this.onFile(d.id)
    this.fetched.push(d.id)
    const now = this.documents.find((x) => x.id === d.id)
    if (now?.sha256 !== d.sha256) throw new SyncError('changed', 'changed')
    return new Blob([this.files.get(d.id)!.slice()]).stream()
  }
  async acknowledge(generation: string) { this.acknowledged.push(generation) }
}

async function fresh() {
  const disk = new MemoryDisk()
  const secret = random()
  const setup = { id: 'phone', vault: 'vault', rpId: 'example.invalid', credential: 'key', salt: random() }
  const copy = await createCopy(disk, origin, setup, secret.slice().buffer)
  const server = new Server()
  server.add('A', 'first document')
  server.add('B', 'second document', { tier: 'redacted', folder: '20-29 Money/21 Bank' })
  return { disk, secret, copy, server }
}

const run = (copy: OpenCopy, server: Remote, signal = new AbortController().signal) => synchronize(copy, server, { signal })
const entry = (copy: OpenCopy, id: string) => copy.catalog.documents.find((d) => d.id === id)
const read = async (copy: OpenCopy, id: string) => new TextDecoder().decode(await copy.read(entry(copy, id)!.file!))

test('a synced copy opens after a restart with the passkey alone, and its storage shows nothing readable', async () => {
  const { disk, secret, copy, server } = await fresh()
  assert.equal(copy.catalog.complete, false)
  await run(copy, server)
  assert.equal(copy.catalog.complete, true)
  assert.deepEqual(server.acknowledged, [server.current().generation])
  const opened = await openCopy(disk, origin, secret.slice().buffer)
  assert.equal(await read(opened, 'B'), 'second document')
  assert.equal(entry(opened, 'B')?.notes, 'note B')
  const stored = [disk.record!.catalog, disk.record!.wrapped, ...disk.objects.values()].map((b) => new TextDecoder().decode(b)).join('') +
    JSON.stringify(disk.record) + [...disk.objects.keys()].join()
  for (const word of ['Title', 'document', 'note', '10-19', 'Bank', 'redacted']) assert.ok(!stored.includes(word), word)
  assert.deepEqual(Object.keys(disk.record!).sort(),
    ['catalog', 'catalogIv', 'credential', 'format', 'id', 'rpId', 'salt', 'vault', 'wrapIv', 'wrapped'])
})

test('another passkey, origin, vault, installation or an altered catalog opens nothing', async () => {
  const { disk, secret } = await fresh()
  const good = structuredClone(disk.record!)
  await assert.rejects(openCopy(disk, origin, random().buffer), /does not open/)
  await assert.rejects(openCopy(disk, 'https://other.invalid', secret.slice().buffer), /does not open/)
  for (const change of [{ vault: 'x' }, { id: 'x' }, { credential: 'x' }]) {
    disk.record = { ...good, ...change }
    await assert.rejects(openCopy(disk, origin, secret.slice().buffer), /does not open/)
  }
  disk.record = { ...good, catalog: good.catalog.slice(1) }
  await assert.rejects(openCopy(disk, origin, secret.slice().buffer), /catalog on this device is damaged/)
  disk.record = { ...good, format: 2 as 1 }
  await assert.rejects(openCopy(disk, origin, secret.slice().buffer), /Another version/)
})

test('an unchanged sync fetches no file, and a change fetches that file alone', async () => {
  const { copy, server, disk } = await fresh()
  await run(copy, server)
  server.fetched = []
  await run(copy, server)
  assert.deepEqual(server.fetched, [])
  server.add('A', 'first document, revised')
  server.documents = server.documents.map((d) => (d.id === 'B' ? { ...d, title: 'Renamed' } : d))
  await run(copy, server)
  assert.deepEqual(server.fetched, ['A'])
  assert.equal(await read(copy, 'A'), 'first document, revised')
  assert.equal(entry(copy, 'B')?.title, 'Renamed')
  assert.equal(disk.objects.size, 2)
})

test('swapped, cut or missing objects never open and are fetched again', async () => {
  const { copy, server, disk } = await fresh()
  await run(copy, server)
  const [a, b] = ['A', 'B'].map((id) => entry(copy, id)!.file!.object)
  const bytes = disk.objects.get(a)!
  disk.objects.set(a, disk.objects.get(b)!)
  await assert.rejects(read(copy, 'A'), /damaged/)
  disk.objects.set(a, bytes.slice(0, -1))
  await assert.rejects(read(copy, 'A'), /damaged/)
  disk.objects.delete(a)
  await assert.rejects(read(copy, 'A'), /damaged/)
  server.fetched = []
  await run(copy, server)
  assert.deepEqual(server.fetched, ['A'])
  assert.equal(await read(copy, 'A'), 'first document')
})

test('an interrupted first sync is never complete, keeps what came, and goes on from there', async () => {
  const { copy, server, disk, secret } = await fresh()
  for (let i = 0; i < 12; i++) server.add('N' + i, 'number ' + i)
  server.onFile = (id) => { if (id === 'N9') throw new SyncError('unreachable', 'gone') }
  await assert.rejects(run(copy, server), (e: SyncError) => e.problem === 'unreachable')
  assert.equal(copy.catalog.complete, false)
  assert.equal(copy.catalog.synced, null)
  assert.deepEqual(server.acknowledged, [])
  const before = copy.catalog.documents.filter((d) => d.file).length
  assert.ok(before >= 8, `${before} kept`)
  assert.equal(availability(entry(copy, 'N9')!), 'missing')
  server.onFile = () => {}
  server.fetched = []
  const later = await openCopy(disk, origin, secret.slice().buffer)
  await run(later, server)
  assert.equal(server.fetched.length, 14 - before)
  assert.equal(later.catalog.complete, true)
  assert.equal(disk.objects.size, 14)
})

test('what left the selection goes before anything is added, even when the sync then fails', async () => {
  const { copy, server, disk } = await fresh()
  await run(copy, server)
  const gone = entry(copy, 'B')!.file!.object
  server.remove('B')
  server.add('A', 'a new version')
  server.onFile = () => { throw new SyncError('unreachable', 'gone') }
  await assert.rejects(run(copy, server))
  assert.equal(entry(copy, 'B'), undefined)
  assert.equal(disk.objects.has(gone), false)
  assert.equal(availability(entry(copy, 'A')!), 'stale')
  assert.equal(await read(copy, 'A'), 'first document')
  assert.equal(copy.catalog.complete, false)
  assert.ok(copy.catalog.synced)
})

test('a catalog without originals drops files, versions and notes', async () => {
  const { copy, server, disk } = await fresh()
  await run(copy, server)
  const scope = { ...server.scope, originals: false }
  await copy.commit(narrowed(copy.catalog, scope))
  assert.ok(copy.catalog.documents.every((d) => !d.file && !d.notes && !d.sha256))
  server.scope = scope
  server.documents = server.documents.map((d) => ({ ...d, sha256: undefined, notes: undefined }))
  server.fetched = []
  await run(copy, server)
  assert.deepEqual(server.fetched, [])
  assert.equal(disk.objects.size, 0)
  assert.equal(copy.catalog.complete, true)
})

test('a narrower selection hides areas and tiers before the server answers', async () => {
  const { copy, server } = await fresh()
  await run(copy, server)
  const ids = (scope: Partial<Server['scope']>) => narrowed(copy.catalog, { ...server.scope, ...scope }).documents.map((d) => d.id)
  assert.deepEqual(ids({ areas: ['20-29'] }), ['B'])
  assert.deepEqual(ids({ tierLimit: 'open' }), ['A'])
  assert.deepEqual(ids({ tierLimit: 'ask' }), ['A', 'B'])
})

test('a document that changes while it is fetched makes the sync ask again', async () => {
  const { copy, server } = await fresh()
  server.onFile = (id) => {
    server.onFile = () => {}
    server.add(id, 'changed meanwhile')
  }
  await run(copy, server)
  assert.equal(copy.catalog.generation, server.current().generation)
  assert.equal(copy.catalog.complete, true)
  server.add('A', 'x')
  // The server's word is not enough: the bytes have to be the version.
  server.files.set('A', text('y'))
  await assert.rejects(run(copy, server), (e: SyncError) => e.problem === 'changed')
  assert.equal(copy.catalog.complete, false)
})

test('another vault, a foreign document or notes in a catalog-only answer change nothing', async () => {
  const { copy, server } = await fresh()
  await run(copy, server)
  const before = copy.catalog
  server.vault = 'other'
  await assert.rejects(run(copy, server), (e: SyncError) => e.problem === 'unknown')
  server.vault = 'vault'
  server.add('C', 'c', { folder: '30-39 Work/31 Job' })
  await assert.rejects(run(copy, server), (e: SyncError) => e.problem === 'refused')
  server.remove('C')
  server.scope = { ...server.scope, originals: false }
  await assert.rejects(run(copy, server), (e: SyncError) => e.problem === 'refused')
  assert.equal(copy.catalog, before)
})

test('a full device says so and keeps what it has', async () => {
  const { copy, server, disk } = await fresh()
  await run(copy, server)
  server.add('C', 'more')
  disk.full = true
  await assert.rejects(run(copy, server), (e: SyncError) => e.problem === 'space')
  await assert.rejects(synchronize(copy, server, { signal: new AbortController().signal, free: async () => 1 }), (e: SyncError) => e.problem === 'space')
  assert.equal(await read(copy, 'A'), 'first document')
})

test('a lock ends the sync, and nothing that comes late changes or opens the copy', async () => {
  const { copy, server, disk } = await fresh()
  const stop = new AbortController()
  server.onFile = () => {
    copy.close()
    stop.abort(new Error('locked'))
  }
  await assert.rejects(run(copy, server, stop.signal))
  assert.equal(copy.closed, true)
  assert.deepEqual(copy.catalog.documents, [])
  await assert.rejects(copy.commit({ ...copy.catalog }), /locked/)
  assert.equal(disk.objects.size, 0)
})

test('a removed copy cannot be written back by a sync that still runs', async () => {
  const { copy, server, disk } = await fresh()
  server.onFile = () => { disk.record = undefined }
  await assert.rejects(run(copy, server))
  assert.equal(disk.record, undefined)
})

/** An encrypted document on the device, and what the owner's passkeys say to the vault's salt. */
async function sealed(credentials: { credential: string; rp: string }[]) {
  const all = await fresh()
  const identity = newIdentity()
  const recipient = await recipientOf(identity)
  const prfSalt = toB64url(random())
  const vaultSecret = random()
  const wraps = await Promise.all(credentials.map(async (c) => ({ ...c, ...(await wrap(identity, vaultSecret, prfSalt, recipient, c.credential)) })))
  const encrypter = new Encrypter()
  encrypter.addRecipient(recipient)
  const cipher = await encrypter.encrypt('secret document')
  all.server.add('S', '', { encrypted: true, size: cipher.length, sha256: hash(cipher) })
  all.server.files.set('S', cipher)
  all.server.key = { recipient, prfSalt, wraps }
  await run(all.copy, all.server)
  const asked: string[][] = []
  const ask: AskPasskey = async (rpId, ids, salt) => {
    assert.equal(rpId, 'example.invalid')
    assert.deepEqual(salt, fromB64url(prfSalt))
    asked.push(ids)
    return { credential: ids[0], secret: vaultSecret.slice().buffer }
  }
  return { ...all, asked, ask, identity }
}

test('an encrypted document stays encrypted in an open copy, and asks for the passkey each time', async () => {
  const { copy, disk, secret, ask, asked, identity } = await sealed([
    { credential: 'other', rp: 'example.invalid' }, { credential: 'key', rp: 'example.invalid' }, { credential: 'key', rp: 'elsewhere.invalid' },
  ])
  const file = entry(copy, 'S')!.file!
  assert.ok(!new TextDecoder().decode(await copy.read(file)).includes('secret document'))
  assert.ok(!JSON.stringify(copy.catalog).includes(identity))
  for (let i = 0; i < 2; i++) assert.equal(new TextDecoder().decode(await readEncrypted(copy, file, ask)), 'secret document')
  // The passkey that opened the copy, not any other.
  assert.deepEqual(asked, [['key'], ['key']])
  // Without a connection too: everything it needs is in the copy.
  const again = await openCopy(disk, origin, secret.slice().buffer)
  assert.equal(new TextDecoder().decode(await readEncrypted(again, entry(again, 'S')!.file!, ask)), 'secret document')
  await assert.rejects(readEncrypted(copy, file, async (_, ids) => ({ credential: ids[0], secret: random().buffer })), /does not open/)
  await assert.rejects(readEncrypted(copy, file, async (_, ids) => ({ credential: ids[0], secret: null })), /can’t open encrypted/)
})

test('a passkey that cannot unlock the vault says so without a prompt, and a lock ends the opening', async () => {
  const none = await sealed([{ credential: 'key', rp: 'elsewhere.invalid' }])
  await assert.rejects(readEncrypted(none.copy, entry(none.copy, 'S')!.file!, none.ask), /under Encryption/)
  assert.deepEqual(none.asked, [])
  // Another passkey of the owner's may answer when this device's own cannot.
  const other = await sealed([{ credential: 'other', rp: 'example.invalid' }])
  const file = entry(other.copy, 'S')!.file!
  assert.equal(new TextDecoder().decode(await readEncrypted(other.copy, file, other.ask)), 'secret document')
  await assert.rejects(readEncrypted(other.copy, file, async (...args) => { other.copy.close(); return other.ask(...args) }), /locked/)
})

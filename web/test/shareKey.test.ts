// A shared file from the service worker's encryption (public/sw.js) to the unlocked copy that opens it.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'
import type { Disk, Head } from '../src/offlineDisk.ts'
import { createCopy, openCopy } from '../src/offlineStore.ts'
import { sharedAbout, sharedContent } from '../src/shareKey.ts'
import type { SealedFile, ShareKey } from '../src/shared.ts'

const origin = 'https://example.invalid'
const random = (length = 32) => crypto.getRandomValues(new Uint8Array(length))

const worker = { self: { location: { origin }, addEventListener() {} }, crypto, Blob, TextEncoder, Uint8Array, DataView } as Record<string, unknown>
runInNewContext(readFileSync(new URL('../public/sw.js', import.meta.url), 'utf8') + '\nself.seal = seal', worker)
const seal = (worker.self as { seal: (key: ShareKey, id: string, file: File) => Promise<SealedFile['sealed']> }).seal

function disk(): Disk {
  let record: Head | undefined
  return {
    head: async () => structuredClone(record), save: async (head) => { record = structuredClone(head) }, drop: async () => { record = undefined },
    names: async () => [], write: async () => {}, read: async () => new Blob([]).stream(), remove: async () => {}, clear: async () => {},
  }
}

const setup = (id = 'device') => ({ id, vault: 'vault', rpId: 'example.invalid', credential: 'key', salt: random() })

async function shared(content: Uint8Array<ArrayBuffer>) {
  const store = disk()
  const secret = random()
  const copy = await createCopy(store, origin, setup(), secret.slice().buffer)
  const record = await copy.newShareKey()
  const file: SealedFile = { id: 'one', added: 1, sealed: await seal(record, 'one', new File([content], 'Example letter.pdf', { type: 'application/pdf' })) }
  return { store, secret, copy, record, file }
}

test('a shared file opens only with the unlocked copy, also after a restart', async () => {
  const content = new TextEncoder().encode('an invented letter')
  const { store, secret, copy, record, file } = await shared(content)
  const stored = Buffer.concat([Buffer.from(file.sealed.about), Buffer.from(await file.sealed.content.arrayBuffer())]).toString('latin1')
  assert.ok(!stored.includes('Example letter') && !stored.includes('invented'))
  copy.close()
  await assert.rejects(copy.openShareKey(record), /locked/)
  const again = await openCopy(store, origin, secret.slice().buffer)
  const key = { id: record.id, key: (await again.openShareKey(record))! }
  assert.equal(key.key.extractable, false)
  assert.deepEqual(await sharedAbout(key, origin, file), { name: 'Example letter.pdf', type: 'application/pdf', size: content.length })
  assert.deepEqual(new Uint8Array(await sharedContent(key, origin, file)), content)
  const other = await createCopy(disk(), origin, setup(), random().buffer)
  assert.equal(await other.openShareKey(record), undefined)
})

test('a file of several pieces opens whole, and not when it was cut, swapped or changed', async () => {
  const piece = 4 * 1024 * 1024
  for (const size of [piece, 2 * piece + 5]) {
    const content = new Uint8Array(size).map((_, i) => i % 251)
    const { copy, record, file } = await shared(content)
    const key = { id: record.id, key: (await copy.openShareKey(record))! }
    assert.ok(Buffer.from(await sharedContent(key, origin, file)).equals(Buffer.from(content)))
    const whole = file.sealed.content
    const changed = new Uint8Array(await whole.arrayBuffer())
    changed[100] ^= 1
    const step = piece + 16
    for (const bad of [whole.slice(0, step - 1), whole.slice(0, whole.size - 1), new Blob([changed]), new Blob([]),
      ...(size > piece ? [whole.slice(0, step), new Blob([whole.slice(step, 2 * step), whole.slice(0, step), whole.slice(2 * step)])] : [])]) {
      await assert.rejects(sharedContent(key, origin, { ...file, sealed: { ...file.sealed, content: bad } }), /damaged/)
    }
    await assert.rejects(sharedAbout(key, origin, { ...file, id: 'two' }))
    await assert.rejects(sharedAbout(key, 'https://other.invalid', file))
  }
})

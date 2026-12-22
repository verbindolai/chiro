import { clearShell, installReader, lockOtherReaders } from './offlineShell.ts'
import { testRecord } from './shared.ts'
import { wrappingKey } from './vaultkey.ts'
import { passkeySecret } from './webauthn.ts'

type Bytes = Uint8Array<ArrayBuffer>
type Parameters = { credential: string; rpId: string; id: string; salt: Bytes }
export type Sample = Parameters & { version: 1; wrapIv: Bytes; wrapped: ArrayBuffer; fileIv: Bytes }
const purpose = 'chiro offline test v1'
const random = (length: number) => crypto.getRandomValues(new Uint8Array(length))
const utf8 = (text: string) => new TextEncoder().encode(text)

// A different ticket for each test. No vault file or test PDF is bundled with the app.
function ticket(): Bytes {
  const stream = `BT /F1 22 Tf 36 160 Td (chiro - Offline test) Tj 0 -45 Td /F1 14 Tf (Train ticket ${crypto.randomUUID().slice(0, 8)}) Tj ET\n`
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 360 240] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>',
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
    `<< /Length ${stream.length} >>\nstream\n${stream}endstream`,
  ]
  let pdf = '%PDF-1.4\n'
  let xref = 'xref\n0 6\n0000000000 65535 f \n'
  objects.forEach((value, i) => {
    xref += String(pdf.length).padStart(10, '0') + ' 00000 n \n'
    pdf += `${i + 1} 0 obj\n${value}\nendobj\n`
  })
  return utf8(`${pdf}${xref}trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n${pdf.length}\n%%EOF\n`)
}

function params(origin: string, record: Parameters, part: 'wrap' | 'ticket', iv: Bytes) {
  return { name: 'AES-GCM', iv, additionalData: utf8(JSON.stringify([purpose, origin, record.id, record.credential, part])) }
}

// Single small synthetic object only. The passkey output and unwrapped key never enter storage.
export async function sealSample(origin: string, setup: Parameters, secret: ArrayBuffer) {
  const wrapIv = random(12)
  const fileIv = random(12)
  const raw = random(32)
  try {
    const key = await wrappingKey(secret, setup.salt, purpose)
    const wrapped = await crypto.subtle.encrypt(params(origin, setup, 'wrap', wrapIv), key, raw)
    const fileKey = await crypto.subtle.importKey('raw', raw, 'AES-GCM', false, ['encrypt'])
    const ciphertext = await crypto.subtle.encrypt(params(origin, setup, 'ticket', fileIv), fileKey, ticket())
    const record: Sample = { ...setup, version: 1, wrapIv, fileIv, wrapped }
    return { record, ciphertext }
  } finally {
    raw.fill(0)
    new Uint8Array(secret).fill(0)
  }
}

export async function openSample(origin: string, record: Sample, secret: ArrayBuffer, ciphertext: ArrayBuffer) {
  try {
    if (record.version !== 1) throw new Error('Unsupported offline test version.')
    const key = await wrappingKey(secret, record.salt, purpose)
    const raw = await crypto.subtle.decrypt(params(origin, record, 'wrap', record.wrapIv), key, record.wrapped)
    try {
      const fileKey = await crypto.subtle.importKey('raw', raw, 'AES-GCM', false, ['decrypt'])
      return new Uint8Array(await crypto.subtle.decrypt(params(origin, record, 'ticket', record.fileIv), fileKey, ciphertext))
    } finally {
      new Uint8Array(raw).fill(0)
    }
  } finally {
    new Uint8Array(secret).fill(0)
  }
}

/** The chosen passkey's own secret for [salt], or why there is none. */
export async function secretFor({ rpId, credential, salt }: Pick<Parameters, 'rpId' | 'credential' | 'salt'>) {
  const answer = await passkeySecret(rpId, [credential], salt)
  if (answer.credential !== credential) {
    if (answer.secret) new Uint8Array(answer.secret).fill(0)
    throw new Error('The browser returned a different passkey. Use the passkey chosen for offline access.')
  }
  if (!answer.secret) {
    throw new Error('This passkey doesn’t work offline, because your browser or its provider doesn’t support PRF. You can still sign in with it.')
  }
  if (answer.secret.byteLength !== 32) {
    new Uint8Array(answer.secret).fill(0)
    throw new Error('Offline access doesn’t work here, because the browser returned an invalid PRF result.')
  }
  return answer.secret
}

async function directory() {
  const root = await navigator.storage.getDirectory()
  return root.getDirectoryHandle('chiro-offline-test', { create: true })
}

export async function prepareSample({ credential, rpId }: { credential: string; rpId: string }) {
  const setup = { credential, rpId, id: crypto.randomUUID(), salt: random(32) }
  const secret = await secretFor(setup)
  const { record, ciphertext } = await sealSample(location.origin, setup, secret)
  void navigator.storage.persist?.().catch(() => false)
  return navigator.locks.request('chiro-offline-test', async () => {
    if (await testRecord()) throw new Error('There is already a sample ticket on this device. Remove it first.')
    const folder = await directory()
    try {
      const file = await folder.getFileHandle(record.id, { create: true })
      const writer = await file.createWritable()
      try {
        await writer.write(ciphertext)
        await writer.close()
      } catch (e) {
        await writer.abort().catch(() => undefined)
        throw e
      }
      await installReader()
      await testRecord({ add: record })
    } catch (error) {
      await folder.removeEntry(record.id).catch(() => undefined)
      await clearShell().catch(() => undefined)
      throw error
    }
  })
}

export async function unlockSample(record: Sample) {
  const secret = await secretFor(record)
  try {
    const folder = await directory()
    const handle = await folder.getFileHandle(record.id)
    const file = await handle.getFile()
    return await openSample(location.origin, record, secret, await file.arrayBuffer())
  } catch {
    throw new Error('The sample ticket can’t be opened. Try the passkey you chose for it, or remove the ticket and prepare it again online.')
  } finally {
    new Uint8Array(secret).fill(0)
  }
}

export async function removeSample() {
  await navigator.locks.request('chiro-offline-test', async () => {
    lockOtherReaders('lock')
    const root = await navigator.storage.getDirectory()
    try {
      await root.removeEntry('chiro-offline-test', { recursive: true })
    } catch (e) {
      if (!(e instanceof DOMException && e.name === 'NotFoundError')) throw e
    }
    await testRecord('remove')
    lockOtherReaders('removed')
    await clearShell()
  })
}

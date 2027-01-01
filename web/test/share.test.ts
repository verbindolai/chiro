// The recipient's side of a share link (the share service's open.js), with files that
// core's ShareFolderTest writes byte for byte. Run with `pnpm test`.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
// @ts-expect-error plain JavaScript: the service serves it as it is
import { open, readHeader } from '../../server/src/main/resources/chiro-share/open.js'

const SECRET = 'AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8'

function shared(name: string): ArrayBuffer {
  const text = readFileSync(new URL(`../../core/src/test/resources/share/${name}.b64`, import.meta.url), 'utf8')
  return Uint8Array.from(Buffer.from(text, 'base64')).buffer
}

function check(document: { title: string; name: string; type: string; content: Uint8Array }) {
  assert.equal(document.title, 'Rechnung über 12 €')
  assert.equal(document.name, 'rechnung.txt')
  assert.equal(document.type, 'text/plain')
  assert.equal(new TextDecoder().decode(document.content), 'what the document says')
}

test('opens a file with the secret from the link', async () => {
  const file = shared('plain')
  assert.equal(readHeader(file).needsPassword, false)
  assert.equal(readHeader(file).expires.getTime(), 1_800_000_000_000)
  check(await open(file, SECRET))
})

test('opens a file with a password, however the keyboard composes it', async () => {
  const file = shared('password')
  assert.equal(readHeader(file).needsPassword, true)
  check(await open(file, SECRET, 'Grüße 1'.normalize('NFD')))
})

test('a wrong password, a wrong secret or a changed file opens nothing', async () => {
  await assert.rejects(open(shared('password'), SECRET, 'Gruesse 1'))
  await assert.rejects(open(shared('password'), SECRET))
  await assert.rejects(open(shared('plain'), `B${SECRET.slice(1)}`))

  // The end time is readable, but nobody can move it without the browser noticing.
  const later = new Uint8Array(shared('plain'))
  const at = Buffer.from(later).indexOf('1800000000')
  later[at] = '2'.charCodeAt(0)
  assert.equal(readHeader(later.buffer).expires.getTime(), 2_800_000_000_000)
  await assert.rejects(open(later.buffer, SECRET))
})

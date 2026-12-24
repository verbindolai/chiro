// The name the inbox shows before it files a document (src/fileName.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { canonicalName, isAgeFile } from '../src/fileName.ts'

test('a title with the date or the ending in it does not repeat them', () => {
  assert.equal(canonicalName('2020-03-17', '', '2020-03-17_tresor.zip.age', 'x.age'), '2020-03-17 tresor.zip.age')
  assert.equal(canonicalName('2020-03-17', 'Kranhaus Bau', '2020-03-17 - Angebot.PDF', 'x.pdf'), '2020-03-17 Kranhaus Bau - Angebot.pdf')
  assert.equal(canonicalName('2020-03-17', '', '2019-01-02 Angebot', 'x.pdf'), '2020-03-17 2019-01-02 Angebot.pdf')
  assert.equal(canonicalName('2020-03-17', '', '2020-03-17 - 2020-03-20 Reise', 'x.pdf'), '2020-03-17 2020-03-17 - 2020-03-20 Reise.pdf')
  assert.equal(canonicalName('2020-03-17', '', '2020-03-17', 'x.pdf'), '2020-03-17 2020-03-17.pdf')
})

test('a name holds no forbidden character and is cut at 100', () => {
  assert.equal(canonicalName('2020-03-17', '', 'Angebot 3/4: Dach?', 'x.pdf'), '2020-03-17 Angebot 3-4- Dach-.pdf')
  const long = canonicalName('2020-03-17', '', 'a'.repeat(200), 'x.pdf')
  assert.equal(long.length, 104)
  assert.ok(long.endsWith('….pdf'))
})

test('an age file is known by its first bytes', () => {
  const bytes = (text: string) => new TextEncoder().encode(text)
  assert.equal(isAgeFile(bytes('age-encryption.org/v1\n-> X25519 abc')), true)
  assert.equal(isAgeFile(bytes('-----BEGIN AGE ENCRYPTED FILE-----\nabc')), true)
  assert.equal(isAgeFile(bytes('%PDF-1.7')), false)
})

// The names shared files go into the inbox with (src/shared.ts): the inbox takes a name only with an
// extension it files, without folders or a leading dot, and of at most 200 characters. Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { mergeShared, uploadName, type PassingFile, type SealedFile } from '../src/shared.ts'

test('a name with an extension the inbox takes stays as it is', () => {
  assert.equal(uploadName('Scan 2026-03-14 Stadtwerke.pdf', 'application/pdf'), 'Scan 2026-03-14 Stadtwerke.pdf')
  assert.equal(uploadName('IMG_0042.JPG', 'image/jpeg'), 'IMG_0042.JPG')
  assert.equal(uploadName('Beleg.heic', ''), 'Beleg.heic')
})

test('a name without one gets the extension of its type', () => {
  assert.equal(uploadName('Scan 14 Mar', 'application/pdf'), 'Scan 14 Mar.pdf')
  assert.equal(uploadName('Kassenbon', 'image/jpeg'), 'Kassenbon.jpg')
  assert.equal(uploadName('Mietvertrag.v2', 'application/pdf'), 'Mietvertrag.v2.pdf')
  assert.equal(uploadName('photo', 'IMAGE/PNG'), 'photo.png')
})

test('an unknown type keeps the name, for the server to refuse with its reason', () => {
  assert.equal(uploadName('Brief.docx', 'application/vnd.openxmlformats-officedocument.wordprocessingml.document'), 'Brief.docx')
  assert.equal(uploadName('drawing', 'image/svg+xml'), 'drawing')
})

test('folders, leading dots and empty names', () => {
  assert.equal(uploadName('Download/Scans/Rechnung.pdf', 'application/pdf'), 'Rechnung.pdf')
  assert.equal(uploadName('C:\\Scans\\Rechnung.pdf', 'application/pdf'), 'Rechnung.pdf')
  assert.equal(uploadName('.hidden.pdf', 'application/pdf'), 'hidden.pdf')
  assert.equal(uploadName('', 'application/pdf'), 'Shared file.pdf')
  assert.equal(uploadName('  ', 'image/webp'), 'Shared file.webp')
})

test('a long name is shortened before its extension', () => {
  const long = `${'Kontoauszug '.repeat(30)}.pdf`
  const name = uploadName(long, 'application/pdf')
  assert.ok(name.length <= 200, `${name.length} characters`)
  assert.ok(name.endsWith('.pdf'))
  const bare = uploadName('x'.repeat(300), 'image/jpeg')
  assert.equal(bare.length, 200)
  assert.ok(bare.endsWith('.jpg'))
})

test('a file still in memory stands for its encrypted copy until that is gone', () => {
  const sealed = (id: string, added: number) => ({ id, added, sealed: {} }) as SealedFile
  const passing = (id: string, added: number, stored: boolean) => ({ id, added, stored, name: `${id}.pdf`, type: '', size: 1 }) as PassingFile
  const all = mergeShared([sealed('new', 3), sealed('earlier', 1)], [passing('new', 3, true), passing('added elsewhere', 2, true), passing('memory only', 4, false)])
  assert.deepEqual(all.map((f) => [f.id, 'sealed' in f]), [['earlier', true], ['new', false], ['memory only', false]])
})

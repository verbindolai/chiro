import assert from 'node:assert/strict'
import { test } from 'node:test'
import { foldersOf, searchDocuments } from '../src/offlineSearch.ts'
import type { Entry } from '../src/offlineStore.ts'

const doc = (id: string, over: Partial<Entry>): Entry => ({
  id, title: id, folder: '10-19 Haus/11 Miete', fileName: id + '.pdf', tier: 'open', media: 'pdf', size: 1, sha256: 'x', ...over,
})
const documents = [
  doc('a', { title: 'Mietvertrag', date: '2024-01-01', type: 'contract' }),
  doc('b', { title: 'Rechnung März', date: '2025-03-01', correspondent: 'Stadtwerke Musterstadt', type: 'invoice', file: { object: 'o', sha256: 'x', size: 1 } }),
  doc('c', { title: 'Brief', date: '2025-05-01', folder: '20-29 Geld/21 Bank', notes: 'wegen Mietvertrag', tags: ['steuer'] }),
]
const ids = (filter: Partial<Parameters<typeof searchDocuments>[1]>) =>
  searchDocuments(documents, { text: '', folder: '', type: '', here: false, ...filter }).map((d) => d.id).join('')

test('every word has to be there, whatever its case and accents, titles first', () => {
  assert.equal(ids({}), 'cba')
  assert.equal(ids({ text: 'mietvertrag' }), 'ac')
  assert.equal(ids({ text: 'stadtwerke MARZ' }), 'b')
  assert.equal(ids({ text: 'steuer bank' }), 'c')
  assert.equal(ids({ text: 'nichts davon' }), '')
})

test('folder, type and what opens here narrow the list', () => {
  assert.equal(ids({ folder: '10-19 Haus' }), 'ba')
  assert.equal(ids({ folder: '10-19' }), '')
  assert.equal(ids({ type: 'invoice' }), 'b')
  assert.equal(ids({ here: true }), 'b')
  assert.deepEqual(foldersOf(documents), ['10-19 Haus', '10-19 Haus/11 Miete', '20-29 Geld', '20-29 Geld/21 Bank'])
})

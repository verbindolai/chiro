// How the app writes what runs here (src/format.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { buildName, bytes, count, grouped, scriptLine, scriptsLine } from '../src/format.ts'

test('a release is its number, any other build carries its commit', () => {
  assert.equal(buildName('1.8.0', 'abcdef0123456789'), '1.8.0')
  assert.equal(buildName('main', 'abcdef0123456789'), 'main (abcdef0)')
  assert.equal(buildName('dev', 'unknown'), 'dev')
  assert.equal(buildName(undefined, undefined), '')
})

test('counts are grouped as the reader writes numbers', () => {
  assert.equal(count(12480, 'document', undefined, 'en'), '12,480 documents')
  assert.equal(count(12480, 'document', undefined, 'de'), '12.480 documents')
  assert.equal(count(1, 'document', undefined, 'de'), '1 document')
  assert.equal(count(2, 'category', 'categories', 'en'), '2 categories')
})

test('sizes have at most one decimal, with the reader’s own separator', () => {
  assert.equal(bytes(undefined), '')
  assert.equal(bytes(812, 'en'), '812 B')
  assert.equal(bytes(1300, 'en'), '1 KB')
  assert.equal(bytes(1.5 * 1024 * 1024, 'en'), '1.5 MB')
  assert.equal(bytes(1.5 * 1024 * 1024, 'de'), '1,5 MB')
  assert.equal(bytes(1234.5 * 1024 ** 3, 'en'), '1,234.5 GB')
  assert.equal(bytes(1234.5 * 1024 ** 3, 'de'), '1.234,5 GB')
})

test('the scripts of a PDF: how many are different, how often, and what runs them', () => {
  const jump = { text: 'this.pageNum = 1;', uses: 1750, runs: ['when you click a link'], alike: ['this.pageNum = 2;'] }
  assert.equal(scriptsLine([jump, { text: 'x()', uses: 1 }]), `3 scripts, used ${grouped(1751)} times`)
  assert.equal(scriptsLine([{ text: 'x()', uses: 1 }]), '1 script')
  assert.equal(scriptsLine([jump], 4), '6 scripts')
  assert.equal(scriptLine(jump), `Used ${grouped(1750)} times, when you click a link`)
  assert.equal(scriptLine({ text: 'x()', uses: 1 }), 'Used once, chiro can’t tell what runs it')
})

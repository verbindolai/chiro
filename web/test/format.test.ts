// How the app writes what runs here (src/format.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { buildName, scriptLine, scriptsLine } from '../src/format.ts'

test('a release is its number, any other build carries its commit', () => {
  assert.equal(buildName('1.8.0', 'abcdef0123456789'), '1.8.0')
  assert.equal(buildName('main', 'abcdef0123456789'), 'main (abcdef0)')
  assert.equal(buildName('dev', 'unknown'), 'dev')
  assert.equal(buildName(undefined, undefined), '')
})

test('the scripts of a PDF: how many are different, how often, and what runs them', () => {
  const jump = { text: 'this.pageNum = 1;', uses: 1750, runs: ['when you click a link'], alike: ['this.pageNum = 2;'] }
  assert.equal(scriptsLine([jump, { text: 'x()', uses: 1 }]), '3 scripts, used 1751 times')
  assert.equal(scriptsLine([{ text: 'x()', uses: 1 }]), '1 script')
  assert.equal(scriptsLine([jump], 4), '6 scripts')
  assert.equal(scriptLine(jump), 'Used 1750 times, when you click a link')
  assert.equal(scriptLine({ text: 'x()', uses: 1 }), 'Used once, chiro can’t tell what runs it')
})

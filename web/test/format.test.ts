// How the app writes what runs here (src/format.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { buildName } from '../src/format.ts'

test('a release is its number, any other build carries its commit', () => {
  assert.equal(buildName('1.8.0', 'abcdef0123456789'), '1.8.0')
  assert.equal(buildName('main', 'abcdef0123456789'), 'main (abcdef0)')
  assert.equal(buildName('dev', 'unknown'), 'dev')
  assert.equal(buildName(undefined, undefined), '')
})

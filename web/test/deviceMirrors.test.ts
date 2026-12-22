import assert from 'node:assert/strict'
import { test } from 'node:test'
import { findDevice, offlineTiers, tierState, type Installation } from '../src/deviceMirrors.ts'
import { getPasskeyWithSecret } from '../src/webauthn.ts'

test('only an exact installation and vault match can identify a retirement', () => {
  const local = { vault: 'one', id: 'phone' } as Installation
  const device = {
    id: 'phone', name: 'Phone', version: 3, retired: '2026-01-02',
    scope: { areas: ['10-19'], tierLimit: 'open', originals: false },
  }
  assert.equal(findDevice(local, { vault: 'one', devices: [device] }), device)
  assert.equal(findDevice(local, { vault: 'two', devices: [device] }), undefined)
  assert.equal(findDevice(local, { vault: null, devices: [] }), undefined)
  assert.equal(findDevice(local, { vault: 'one', devices: [{ ...device, id: 'other' }] }), undefined)
})

test('device confirmation can check PRF while keeping it out of the signed-in API request', async (t) => {
  const secret = crypto.getRandomValues(new Uint8Array(32))
  const salt = crypto.getRandomValues(new Uint8Array(32))
  const id = 'dGVzdA'
  Object.defineProperty(navigator, 'credentials', { configurable: true, value: {
    async get({ publicKey }) {
      assert.equal(publicKey.userVerification, 'required')
      assert.equal(publicKey.extensions.prf.eval.first, salt)
      assert.equal(publicKey.allowCredentials.length, 1)
      return {
        id, type: 'public-key', rawId: new TextEncoder().encode('test').buffer, response: {},
        getClientExtensionResults: () => ({ prf: { results: { first: secret.buffer } } }),
      }
    },
  } })
  t.after(() => { Reflect.deleteProperty(navigator, 'credentials') })
  const { credential, secret: result } = await getPasskeyWithSecret({
    challenge: id, rpId: 'localhost', userVerification: 'required', allowCredentials: [{ id }],
  }, salt)
  assert.equal(result, secret.buffer)
  assert.deepEqual(credential.clientExtensionResults, {})
  assert.equal(credential.id, id)
})

test('a tier waits for a confirmation, or stops, as the policies say', () => {
  const tiers = [{ id: 'open', name: 'Open' }, { id: 'redacted', name: 'Redacted', offline: false }, { id: 'ask', name: 'Ask' }]
  const ids = (list: { id: string }[]) => list.map((t) => t.id)
  assert.deepEqual(ids(offlineTiers(tiers, 'ask')), ['open', 'ask'])
  assert.deepEqual(offlineTiers(tiers, 'gone'), [])
  const state = tierState(tiers, { areas: [], originals: true, tierLimit: 'ask', tiers: ['open', 'redacted'] })
  assert.deepEqual([ids(state.held), ids(state.waiting), ids(state.stopped)], [['open'], ['ask'], ['redacted']])
})

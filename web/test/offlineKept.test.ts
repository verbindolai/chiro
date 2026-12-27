import assert from 'node:assert/strict'
import { test, type TestContext } from 'node:test'
import { dropMark, protectStorage, requireProtection, setMark } from '../src/offlineKept.ts'

function storage(t: TestContext, value: unknown) {
  Object.defineProperty(navigator, 'storage', { configurable: true, value })
  t.after(() => { Reflect.deleteProperty(navigator, 'storage') })
}

test('nothing is stored where the browser does not promise to keep it', async (t) => {
  let asked = 0
  let answer = false
  storage(t, { persisted: async () => false, persist: async () => { asked++; return answer } })
  await assert.rejects(requireProtection(), /Install chiro as an app/)
  answer = true
  await requireProtection()
  assert.equal(asked, 2)
  storage(t, { persisted: async () => true, persist: async () => { throw new Error('asked again') } })
  assert.equal(await protectStorage(), true)
  // A browser that cannot promise, or fails to say.
  storage(t, {})
  assert.equal(await protectStorage(), false)
  storage(t, undefined)
  assert.equal(await protectStorage(), false)
})

test('a browser that refuses to remember the device stops nothing', () => {
  setMark({ id: 'phone', vault: 'one' })
  dropMark()
})

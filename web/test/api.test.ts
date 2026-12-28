// What a failed request says (src/api.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { api, ApiError, message } from '../src/api.ts'

const real = globalThis.fetch
afterEach(() => {
  globalThis.fetch = real
})

/** What `api.get` fails with when the browser's fetch does [answer]. */
async function failure(answer: () => Promise<Response>): Promise<unknown> {
  globalThis.fetch = answer
  return api.get('/api/overview').then(
    () => assert.fail('it went through'),
    (e: unknown) => e,
  )
}

test('a request that does not get through says so, not "Failed to fetch"', async () => {
  const e = await failure(() => Promise.reject(new TypeError('Failed to fetch')))
  assert.equal(message(e), 'chiro does not answer. Check the connection, then try again.')
})

test('an answer that is not chiro’s own names its status and a proxy', async () => {
  const e = await failure(() => Promise.resolve(new Response('<h1>Bad Gateway</h1>', { status: 502 })))
  assert.ok(e instanceof ApiError)
  assert.equal(e.status, 502)
  assert.equal(e.message, 'chiro answered with an error (HTTP 502). A proxy in between may be the cause.')
})

test('chiro’s own words for an error stay as they are', async () => {
  const e = await failure(() => Promise.resolve(Response.json({ error: 'An OCR run is under way.' }, { status: 409 })))
  assert.equal(message(e), 'An OCR run is under way.')
})

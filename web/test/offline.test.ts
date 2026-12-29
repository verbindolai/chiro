import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'
import { activeReader } from '../src/offlineShell.ts'
import { opensReader, startSession } from '../src/offlineStart.ts'
import { openSample, prepareSample, sealSample, unlockSample } from '../src/offlineTest.ts'

const origin = 'https://example.invalid'
const random = () => crypto.getRandomValues(new Uint8Array(32))
const setup = () => ({ id: crypto.randomUUID(), credential: 'local', rpId: 'example.invalid', salt: random() })

test('the offline test requires the chosen passkey and a valid PRF result before accessing storage', async (t) => {
  const selected = { ...setup(), credential: 'dGVzdA' }
  const { record } = await sealSample(origin, selected, random().buffer)
  let id = selected.credential
  let first: ArrayBuffer | undefined
  Object.defineProperty(navigator, 'credentials', { configurable: true, value: {
    async get({ publicKey }) {
      assert.equal(publicKey.rpId, selected.rpId)
      assert.equal(publicKey.userVerification, 'required')
      assert.deepEqual(publicKey.allowCredentials, [{ type: 'public-key', id: new TextEncoder().encode('test').buffer }])
      assert.equal(publicKey.extensions.prf.eval.first.byteLength, 32)
      return { id, getClientExtensionResults: () => ({ prf: first ? { results: { first } } : {} }) }
    },
  } })
  t.after(() => { Reflect.deleteProperty(navigator, 'credentials') })
  await assert.rejects(prepareSample(selected), /support PRF/)
  await assert.rejects(unlockSample(record), /support PRF/)
  first = new Uint8Array([1, 2]).buffer
  await assert.rejects(unlockSample(record), /invalid PRF result/)
  assert.ok(new Uint8Array(first).every((b) => b === 0))
  id = 'another'
  first = random().buffer
  await assert.rejects(unlockSample(record), /different passkey/)
  assert.ok(new Uint8Array(first).every((b) => b === 0))
})

test('the offline test stores only a wrapped key and encrypted bytes and can be reopened after a restart', async () => {
  const secret = random()
  const first = secret.slice()
  const saved = await sealSample(origin, setup(), first.buffer)
  assert.ok(first.every((b) => b === 0))
  const { record, ciphertext } = structuredClone(saved)
  assert.equal(new TextDecoder().decode(ciphertext).includes('Train ticket'), false)
  assert.deepEqual(Object.keys(record).sort(), ['credential', 'fileIv', 'id', 'rpId', 'salt', 'version', 'wrapIv', 'wrapped'])
  const second = secret.slice()
  const ticket = await openSample(origin, record, second.buffer, ciphertext)
  assert.match(new TextDecoder().decode(ticket), /^%PDF-1.4[\s\S]*Train ticket/)
  assert.ok(second.every((b) => b === 0))
})

test('another passkey, installation, origin, format or damaged object never opens the test', async () => {
  const secret = random()
  const { record, ciphertext } = await sealSample(origin, setup(), secret.slice().buffer)
  await assert.rejects(openSample(origin, record, random().buffer, ciphertext))
  await assert.rejects(openSample(origin, { ...record, id: crypto.randomUUID() }, secret.slice().buffer, ciphertext))
  await assert.rejects(openSample('https://other.invalid', record, secret.slice().buffer, ciphertext))
  await assert.rejects(openSample(origin, { ...record, version: 2 } as unknown as typeof record, secret.slice().buffer, ciphertext))
  await assert.rejects(openSample(origin, record, secret.slice().buffer, ciphertext.slice(0, -1)))
})

type Net = (request: { url: string }) => Promise<unknown>

function worker({ fetch, stored = true, data = true }: { fetch?: Net; stored?: boolean; data?: boolean | 'broken' } = {}) {
  const source = readFileSync(new URL('../public/sw.js', import.meta.url), 'utf8')
  const assets = ['/index.html', '/assets/main.js', '/pdfjs/cmaps/one.bcmap'].map((path) => [path, 'sha256-test'])
  const handlers = new Map()
  const self = { location: { origin }, addEventListener: (name: string, handler: unknown) => handlers.set(name, handler) }
  const caches = { match: async (path: string) => (stored ? path : undefined) }
  const script = source.replace('/* build */ null', JSON.stringify({ version: 'example', assets })) + '\nprepared = async () => { if (data === "broken") throw new Error("no database"); return data }'
  // Without a network unless the test brings one; a page gives up on it at once.
  const context = { self, URL, caches, data, fetch: fetch ?? (async () => { throw new TypeError('offline') }), setTimeout: (f: () => void) => setTimeout(f, 20),
    Response: class { body: string; constructor(body: string) { this.body = body } static redirect(to: string) { return 'redirect ' + to } } }
  runInNewContext(script, context)
  return (path: string, mode = 'navigate', method = 'GET') => {
    let answer
    const request = { url: new URL(path, origin).href, mode, method, headers: new Headers() }
    handlers.get('fetch')({ request, respondWith: (response: unknown) => { answer = response } })
    return answer
  }
}

test('the worker serves only the exact build paths and never answers for the server', async () => {
  const serve = worker()
  assert.equal(await serve('/offline'), '/index.html')
  assert.equal(await serve('/assets/main.js', 'cors'), '/assets/main.js')
  assert.equal(await serve('/pdfjs/cmaps/one.bcmap', 'cors'), '/pdfjs/cmaps/one.bcmap')
  for (const path of ['/api/session', '/api/documents/1/file', '/api/device-mirrors/1/manifest', '/approvals/example', '/enroll', '/connect',
    '/offline?code=example', '/assets/other.js', '/vaults', 'https://other.invalid/assets/main.js']) {
    assert.equal(serve(path), undefined, path)
    assert.equal(serve(path, 'cors'), undefined, path)
  }
  assert.equal(serve('/api/device-mirrors/preview', 'cors', 'POST'), undefined)
})

test('a page opens from the server while it answers, else in the stored app or the offline reader', async () => {
  const answer = (status: number, text = '') => ({ status, clone: () => ({ text: async () => text }) })
  const page = answer(200, '<script src="/assets/main.js"></script>')
  assert.equal(await worker({ fetch: async () => page })('/'), page)
  const missing = answer(500)
  assert.equal(await worker({ fetch: async () => missing })('/vault'), missing)
  for (const path of ['/', '/vault?q=example', '/documents/1', '/offline-access']) {
    assert.equal(await worker()(path), 'redirect /offline')
    // No answer yet: the stored app starts, and waits where it can be left.
    assert.equal(await worker({ fetch: () => new Promise(() => {}) })(path), '/index.html')
    assert.equal(await worker({ fetch: async () => answer(502) })(path), 'redirect /offline')
    // The database that names the device does not open: the stored app starts all the same, and shows why.
    assert.equal(await worker({ data: 'broken' })(path), 'redirect /offline')
    // Nothing stored here: a page says so, with the browser's own error.
    for (const nothing of [{ data: false }, { stored: false }]) {
      const { body } = await worker(nothing)(path) as unknown as { body: string }
      assert.match(body, /can’t be reached[\s\S]*TypeError: offline/)
    }
  }
  const { body } = await worker({ stored: false, fetch: async () => { throw new Error('<b>') } })('/offline') as unknown as { body: string }
  assert.match(body, /Error: &#60;b&#62;/)
  assert.equal(await worker({ stored: false, fetch: async () => page })('/offline'), page)
})

test('a page of a newer build opens once its files are here, and the stored app when they do not come', async () => {
  const page = { status: 200, clone: () => ({ text: async () => '<script src="/assets/next.js"></script><link href="/assets/main.css">' }) }
  const net = (file: Net): Net => async (request) => (typeof request === 'string' ? file(request) : page)
  const good = worker({ fetch: net(async () => ({ ok: true, headers: {}, blob: async () => 'code' })) })
  assert.equal(await good('/'), page)
  assert.ok(good('/assets/next.js', 'cors'))
  // The page has it now; another one asks the server.
  assert.equal(good('/assets/next.js', 'cors'), undefined)
  assert.equal(await worker({ fetch: net(() => new Promise(() => {})) })('/'), '/index.html')
  assert.equal(await worker({ fetch: net(async () => ({ ok: false, status: 502 })) })('/'), '/index.html')
  // The page itself starts to come and stops.
  const cut = { status: 200, clone: () => ({ text: () => new Promise(() => {}) }) }
  assert.equal(await worker({ fetch: async () => cut })('/'), '/index.html')
})

test('the start gives up on a server that hangs only where offline documents can open instead', async () => {
  const hangs = (signal: AbortSignal) => new Promise((_, reject) => { signal.addEventListener('abort', () => reject(signal.reason)) })
  await assert.rejects(startSession(hangs, Promise.resolve(true), 10))
  const slow = async (signal: AbortSignal) => {
    await new Promise((resolve) => setTimeout(resolve, 60))
    signal.throwIfAborted()
    return 'session'
  }
  assert.equal(await startSession(slow, Promise.resolve(false), 10), 'session')
  assert.ok(opensReader('/') && opensReader('/inbox'))
  for (const path of ['/enroll', '/connect', '/inbox/shared']) assert.equal(opensReader(path), false)
})

test('the first offline reader takes over from an open share-only tab without downloading an archive', async () => {
  const source = readFileSync(new URL('../public/sw.js', import.meta.url), 'utf8')
  let install
  let activated = false
  const self = {
    addEventListener(name, handler) { if (name === 'install') install = handler },
    skipWaiting() { activated = true },
  }
  const caches = { keys: async () => ['other-cache'] }
  runInNewContext(source.replace('/* build */ null', JSON.stringify({ version: 'next', assets: [] })), { self, caches })
  let installing
  install({ waitUntil(task) { installing = task } })
  await installing
  assert.ok(activated)
})

test('setup waits through installation and activation instead of asking the old worker', async () => {
  const next = Object.assign(new EventTarget(), { state: 'installing' })
  const registration = { installing: next, active: { state: 'activated' } }
  const ready = activeReader(registration)
  for (const state of ['installed', 'activating', 'activated']) {
    next.state = state
    next.dispatchEvent(new Event('statechange'))
  }
  assert.equal(await ready, next)
  next.state = 'installed'
  const waiting = activeReader({ waiting: next })
  next.state = 'redundant'
  next.dispatchEvent(new Event('statechange'))
  await assert.rejects(waiting, /replaced/)
})

test('a new build waits for an open offline reader, and only for that', async () => {
  const source = readFileSync(new URL('../public/sw.js', import.meta.url), 'utf8')
  for (const path of ['/offline', '/vault']) {
    let install
    let staged = false
    let replaced = false
    const self = {
      addEventListener(name, handler) { if (name === 'install') install = handler },
      skipWaiting() { replaced = true },
      clients: { matchAll: async () => [{ url: origin + path }] },
    }
    const caches = { keys: async () => ['chiro-shell-previous'] }
    const script = source.replace('/* build */ null', JSON.stringify({ version: 'next', assets: [] }))
    runInNewContext(script + '\nprepared = async () => true; installShell = stage', {
      self, caches, URL, stage: async () => { staged = true },
    })
    let installing
    install({ waitUntil(task) { installing = task } })
    await installing
    assert.ok(staged)
    assert.equal(replaced, path === '/vault')
  }
})

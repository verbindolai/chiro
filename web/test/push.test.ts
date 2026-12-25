import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { existsSync, readFileSync } from 'node:fs'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'
import { deviceId } from '../src/webpush.ts'

const origin = 'https://chiro.example.test'

function worker(tabs: { url: string; focus: () => void }[] = [], userAgent = 'Macintosh') {
  const handlers = new Map<string, (event: unknown) => void>()
  const shown: { title: string; options: Record<string, unknown> }[] = []
  const opened: string[] = []
  const self = {
    location: { origin },
    navigator: { userAgent },
    addEventListener: (name: string, handler: (event: unknown) => void) => handlers.set(name, handler),
    registration: { showNotification: async (title: string, options: Record<string, unknown>) => { shown.push({ title, options }) } },
    clients: { matchAll: async () => tabs, openWindow: async (url: string) => { opened.push(url) } },
  }
  runInNewContext(readFileSync(new URL('../public/sw.js', import.meta.url), 'utf8'), { self, URL })
  const fire = async (name: string, event: object) => {
    let task: unknown
    handlers.get(name)!({ ...event, waitUntil: (t: unknown) => { task = t } })
    await task
  }
  return { fire, shown, opened }
}

const tap = (page: string) => ({ notification: { data: { page }, close() {} } })

test('a push is shown with its page, and one that cannot be read is shown too', async () => {
  const w = worker()
  await w.fire('push', { data: { json: () => ({ title: 'Plan to review', body: 'Desk proposes 2 change(s).', page: '/plans' }) } })
  assert.equal(w.shown[0].title, 'Plan to review')
  assert.equal('icon' in w.shown[0].options, false)
  assert.equal((w.shown[0].options.data as { page: string }).page, '/plans')
  await w.fire('push', { data: { json: () => { throw new SyntaxError() } } })
  await w.fire('push', { data: null })
  assert.equal(w.shown.length, 3)
})

test('a push shows no picture, on Android an empty one, since Chrome there would draw a letter', async () => {
  const w = worker([], 'Mozilla/5.0 (Linux; Android 10; K) Chrome/143.0.0.0 Mobile')
  await w.fire('push', { data: null })
  assert.equal(w.shown[0].options.icon, '/no-icon-96.png')
  assert.ok(existsSync(new URL('../public/no-icon-96.png', import.meta.url)))
})

test('a tap opens the page, focuses a tab that shows it, and never leaves chiro', async () => {
  let focused = 0
  const w = worker([{ url: `${origin}/plans`, focus: () => { focused++ } }])
  await w.fire('notificationclick', tap('/approvals/1?key=once'))
  assert.deepEqual(w.opened, [`${origin}/approvals/1?key=once`])
  await w.fire('notificationclick', tap('/plans'))
  assert.equal(focused, 1)
  await w.fire('notificationclick', tap('//other.invalid/'))
  assert.equal(w.opened.length, 1)
})

test('a browser finds itself in the list by its address', () => {
  const endpoint = 'https://push.example.test/abc'
  assert.equal(deviceId(endpoint), createHash('sha256').update(endpoint).digest('hex').slice(0, 12))
})

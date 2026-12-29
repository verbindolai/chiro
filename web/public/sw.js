// Only a production build knows the exact public files it can cache. Online-only
// installations continue to receive shares without installing an offline copy.
const build = /* build */ null
const prefix = 'chiro-shell-'
const cacheName = prefix + build?.version
const assets = new Set(build?.assets.map(([path]) => path))
const TEST = 'offline-test'
const READER = '/offline'
/** The pages the installed app opens. Never an approval or an enrolment link, nor what the server answers itself. */
const PAGES = /^\/$|^\/(inbox|vault|search|browse|documents|offline-access|chat|plans|requests|trash|clients|ai|mirrors|policies|secrets|encryption|ocr|import|backups|doctor|setup|passkeys|server)(\/|$)/
/** How long the server may take for a page, and then for a newer build's files, before the stored app starts instead. */
const HEAD_START = 800
/** How long a share waits to learn whether the server answers. */
const PATIENCE = 4000
/** Those files, from their arrival until the page they came for asks: path to response. */
const arrived = new Map()
const SHARE_PATH = '/inbox/shared'
const DB_NAME = 'chiro-shared'
const STORE = 'files'
/** At most this many files wait at once; a share past it keeps what fits. */
const MAX_WAITING = 50
/** chiro's own limit for one file in the inbox. */
const MAX_BYTES = 200 * 1024 * 1024
/** Where TEST keeps this device's registration, and the key its shared files are encrypted for (src/shared.ts). */
const INSTALLATION = 2
const SHARE_KEY = 3
/** What a shared file's key is derived for, and how much of the file is encrypted at a time (src/shareKey.ts). */
const SEAL = 'chiro shared file v1'
const PIECE = 4 * 1024 * 1024
/**
 * Files just shared with a device that holds offline documents, in memory only, until the page that
 * lists them asks (takeShared in src/shared.ts): with a connection they need no unlocking.
 */
let held = []
/** How long they wait for that page. */
const HELD = 60_000

/** Whether this browser holds offline data: a device's registration or the sample. */
async function prepared() {
  const db = await open()
  try {
    return await new Promise((resolve, reject) => {
      const count = db.transaction(TEST).objectStore(TEST).count()
      count.onsuccess = () => resolve(count.result > 0)
      count.onerror = () => reject(count.error)
    })
  } finally {
    db.close()
  }
}

async function installShell() {
  const cache = await caches.open(cacheName)
  // addAll commits the batch together, so the page that starts the app is there only with the rest.
  if (await cache.match('/index.html')) return
  // Integrity rejects a different release, an unexpected login page or a fallback index
  // returned in place of a missing file.
  await cache.addAll(build.assets.map(([path, integrity]) =>
    new Request(path, { integrity, cache: 'no-store', credentials: 'omit', redirect: 'error' }),
  ))
}

async function readerOpen() {
  const tabs = await self.clients.matchAll({ type: 'window', includeUncontrolled: true })
  return tabs.some((tab) => new URL(tab.url).pathname === READER)
}

// A share-only worker can stay alive indefinitely in an installed app. Replace it
// immediately. An open offline reader keeps its matching build until its tabs close.
self.addEventListener('install', (event) => {
  if (!build) return
  event.waitUntil((async () => {
    // Leave the share database alone on an online-only worker upgrade.
    const previous = (await caches.keys()).some((name) => name.startsWith(prefix))
    if (previous && await prepared()) {
      await installShell()
      if (await readerOpen()) return
    }
    await self.skipWaiting()
  })())
})

self.addEventListener('activate', (event) => {
  if (build) event.waitUntil(caches.keys().then((keys) =>
    Promise.all(keys.filter((key) => key.startsWith(prefix) && key !== cacheName).map((key) => caches.delete(key))),
  ))
})

self.addEventListener('message', (event) => {
  if (!event.ports[0]) return
  const reply = (value) => event.ports[0].postMessage(value)
  if (event.data === 'offline-size') return reply(build?.size)
  if (event.data === 'take-shared') {
    reply(held)
    held = []
    return
  }
  if (event.data !== 'prepare-offline') return
  if (!build) return reply(false)
  event.waitUntil(installShell().then(() => reply(true), async () => {
    if (!(await prepared())) await caches.delete(cacheName)
    reply(false)
  }))
})

self.addEventListener('fetch', (event) => {
  const request = event.request
  const url = new URL(request.url)
  if (url.origin !== self.location.origin) return
  if (request.method === 'POST' && url.pathname === SHARE_PATH) {
    event.respondWith(receive(request))
    return
  }
  if (!build || request.method !== 'GET' || request.headers.has('Range')) return
  if (request.mode === 'navigate' && PAGES.test(url.pathname)) {
    event.respondWith(online(request))
    return
  }
  if (url.search || url.pathname === '/index.html') return
  const file = request.mode !== 'navigate' && arrived.get(url.pathname)
  if (file) {
    arrived.delete(url.pathname)
    event.respondWith(file)
    return
  }
  const reader = request.mode === 'navigate' && url.pathname === READER
  if (!reader && (request.mode === 'navigate' || !assets.has(url.pathname))) return
  event.respondWith(reader ? stored(request) : serve(request, url.pathname))
})

// A push from chiro, encrypted for this browser. It names a client and a page, never a document.
self.addEventListener('push', (event) => {
  let push = {}
  try {
    push = event.data?.json() ?? {}
  } catch {
    // Browsers want something shown for every push.
  }
  event.waitUntil(self.registration.showNotification(push.title ?? 'chiro', {
    body: push.body ?? 'Something needs you.',
    // The push says itself that it is chiro's. Chrome on Android draws a letter where a push has no
    // picture, so there it gets an empty one.
    ...(/Android/.test(self.navigator?.userAgent ?? '') ? { icon: '/no-icon-96.png' } : {}),
    badge: '/badge-96.png',
    tag: push.tag ?? '',
    data: { page: push.page ?? '/' },
  }))
})

// A tap opens the push's page: in the tab that shows it already, else in one of its own, so that
// nothing unsaved in another tab is lost.
self.addEventListener('notificationclick', (event) => {
  event.notification.close()
  const url = new URL(event.notification.data?.page ?? '/', self.location.origin)
  if (url.origin !== self.location.origin) return
  event.waitUntil((async () => {
    const tabs = await self.clients.matchAll({ type: 'window', includeUncontrolled: true })
    const tab = tabs.find((t) => t.url === url.href)
    await (tab ? tab.focus() : self.clients.openWindow(url.href))
  })())
})

async function serve(request, path) {
  return await caches.match(path, { cacheName }).catch(() => undefined) ?? fetch(request)
}

/** The offline reader, which needs no server where the app is stored. */
async function stored(request) {
  let broken
  const shell = await caches.match('/index.html', { cacheName }).catch((e) => { broken = e })
  return shell ?? fetch(request).catch((e) => unreachable(e, broken))
}

/**
 * Neither the server nor a stored app. Safari shows a blank page and then a message about this
 * worker, so this says what is wrong, with the errors as the browser gave them.
 */
function unreachable(...errors) {
  const escape = (text) => text.replace(/[&<>]/g, (c) => `&#${c.charCodeAt(0)};`)
  const exact = errors.filter(Boolean).map((e) => `<p><code>${escape(String(e))}</code></p>`).join('')
  return new Response(`<!doctype html>
<html lang="en">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>chiro</title>
<style>
:root { color-scheme: light dark }
body { max-width: 24rem; margin: 20vh auto 0; padding: 0 1.5rem; font: 1rem/1.5 system-ui, sans-serif }
code { overflow-wrap: anywhere }
</style>
<h1>No connection</h1>
<p>chiro can’t be reached, and the app isn’t stored on this device. Check the connection, and the VPN if you use one.</p>
<p>If you set up offline access here, open chiro once with a connection. It then stores the app again.</p>
${exact}
<p><a href="">Try again</a></p>
</html>`, { status: 503, headers: { 'Content-Type': 'text/html; charset=utf-8' } })
}

/**
 * A page of the archive from the server. Where it does not come at once, the app as it is stored here
 * starts instead: its loading page leads to the offline documents, and gives up on the server by
 * itself (src/offlineStart.ts). Where there is no server at all, the offline reader opens.
 */
async function online(request) {
  const answer = fetch(request)
  const ready = async () => {
    const shell = await caches.match('/index.html', { cacheName })
    // Only a device with offline documents stores the app. When the browser cannot open the database
    // that says so, the app still starts, and shows that error.
    return shell && await prepared().catch(() => true) ? shell : undefined
  }
  let broken
  const shell = await ready().catch((e) => { broken = e })
  if (!shell) return answer.catch((e) => unreachable(e, broken))
  const page = await within(HEAD_START, answer.then(whole, () => 'none'))
  // A proxy in front of a server that is off answers for it.
  if (page === 'none' || [502, 503, 504].includes(page?.response.status)) return Response.redirect(READER, 302)
  // Without its script a page stays blank: one of a newer build only opens with its files.
  if (page && (page.missing.length === 0 || await within(HEAD_START, bring(page.missing)))) return page.response
  return shell
}

/** What [work] gives, or undefined when it fails or takes longer than [time]. */
function within(time, work) {
  const late = new Promise((resolve) => { setTimeout(resolve, time) })
  return Promise.race([work, late]).catch(() => undefined)
}

/** A page once all of it is here, and which of its files are not stored: after an update of the server, the new build's. */
async function whole(response) {
  const text = await response.clone().text()
  const files = [...text.matchAll(/"(\/assets\/[^"?]+)"/g)].map(([, path]) => path)
  return { response, missing: [...new Set(files)].filter((path) => !assets.has(path)) }
}

async function bring(paths) {
  const files = await Promise.all(paths.map(async (path) => {
    const response = await fetch(path)
    if (!response.ok) throw new Error(`${path}: ${response.status}`)
    return [path, new Response(await response.blob(), { headers: response.headers })]
  }))
  for (const [path, file] of files) arrived.set(path, file)
  return true
}

/** Whether chiro answers, so that the page that takes the files from memory will open. */
async function reachable() {
  try {
    return (await fetch('/health', { cache: 'no-store', credentials: 'omit', signal: AbortSignal.timeout(PATIENCE) })).ok
  } catch {
    return false
  }
}

function shareBlocked() {
  return new Response('Nothing was saved, because chiro can’t be reached. Share the files again when you have a connection.', {
    status: 409, headers: { 'Content-Type': 'text/plain; charset=utf-8' },
  })
}

/** The shared files kept, then the page that lists them, which says how many were not kept. */
async function receive(request) {
  let refused = 0
  let kept = true
  try {
    const target = await shareTarget()
    // Offline documents are here, and no key yet that a shared file could be encrypted for: it can
    // only pass through memory, which takes a connection.
    if (target.installed && !target.key && !(await reachable())) return shareBlocked()
    const form = await request.formData()
    const files = form.getAll('files').filter((f) => typeof f !== 'string')
    const db = await open()
    try {
      let room = MAX_WAITING - (await waiting(db))
      const records = []
      const passing = []
      for (const file of files) {
        if (file.size === 0 || file.size > MAX_BYTES || room <= 0) {
          refused++
          continue
        }
        room--
        const record = { id: crypto.randomUUID(), added: Date.now() }
        const plain = { ...record, name: file.name, type: file.type, size: file.size, file }
        if (target.installed) passing.push(plain)
        if (!target.installed) records.push(plain)
        else if (target.key) records.push({ ...record, sealed: await seal(target.key, record.id, file) })
      }
      if (target.installed && !target.key) kept = false
      else if (!(await keep(db, records, target))) {
        // Offline access was set up or its key replaced meanwhile.
        if (!target.installed || !(await reachable())) return shareBlocked()
        kept = false
      }
      hold(passing.map((file) => ({ ...file, stored: kept })))
    } finally {
      db.close()
    }
  } catch {
    // A form that cannot be read, or storage that is full or off (a private window): the page says
    // that nothing was kept.
    return Response.redirect(`${SHARE_PATH}?failed=1`, 303)
  }
  const query = new URLSearchParams()
  if (refused > 0) query.set('refused', refused)
  // Nothing but memory has them: a page that comes too late says so.
  if (!kept) query.set('passing', 1)
  return Response.redirect(query.size > 0 ? `${SHARE_PATH}?${query}` : SHARE_PATH, 303)
}

function hold(files) {
  if (files.length === 0) return
  held = [...held, ...files]
  setTimeout(() => { held = held.filter((file) => !files.includes(file)) }, HELD)
}

/** How this browser keeps a shared file: as it is, or encrypted once the device holds offline documents. */
async function shareTarget() {
  const db = await open()
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction(TEST)
      const installation = tx.objectStore(TEST).count(INSTALLATION)
      const key = tx.objectStore(TEST).get(SHARE_KEY)
      tx.oncomplete = () => resolve({ installed: installation.result > 0, key: installation.result > 0 ? key.result : undefined })
      tx.onerror = () => reject(tx.error)
      tx.onabort = () => reject(tx.error)
    })
  } finally {
    db.close()
  }
}

/**
 * Encrypts a shared file, and its name, for the device's share key: a one-time key agrees with it on
 * the file's own AES key. Only the unlocked offline copy opens it again (src/shareKey.ts).
 */
async function seal(key, id, file) {
  const curve = { name: 'ECDH', namedCurve: 'P-256' }
  const once = await crypto.subtle.generateKey(curve, false, ['deriveBits'])
  const publicKey = await crypto.subtle.exportKey('raw', once.publicKey)
  const theirs = await crypto.subtle.importKey('raw', key.publicKey, curve, false, [])
  const base = await crypto.subtle.importKey(
    'raw', await crypto.subtle.deriveBits({ name: 'ECDH', public: theirs }, once.privateKey, 256), 'HKDF', false, ['deriveKey'],
  )
  const utf8 = (text) => new TextEncoder().encode(text)
  const aes = await crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt: publicKey, info: utf8(SEAL) }, base, { name: 'AES-GCM', length: 256 }, false, ['encrypt'],
  )
  const encrypt = (part, index, plain) => {
    // The key serves this file alone, so a counter is a nonce. The part marks the last piece: a cut file does not open.
    const iv = new Uint8Array(12)
    iv[0] = part
    new DataView(iv.buffer).setUint32(8, index)
    return crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: utf8(JSON.stringify([SEAL, self.location.origin, key.id, id])) }, aes, plain)
  }
  const about = await encrypt(0, 0, utf8(JSON.stringify({ name: file.name, type: file.type, size: file.size })))
  const pieces = []
  for (let at = 0; at < file.size; at += PIECE) {
    const last = at + PIECE >= file.size
    pieces.push(new Blob([await encrypt(last ? 2 : 1, at / PIECE, await file.slice(at, at + PIECE).arrayBuffer())]))
  }
  return { key: key.id, publicKey, about, content: new Blob(pieces) }
}

function open() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DB_NAME, 2)
    request.onupgradeneeded = (event) => {
      if (event.oldVersion < 1) request.result.createObjectStore(STORE, { keyPath: 'id' })
      request.result.createObjectStore(TEST)
    }
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error)
  })
}

function waiting(db) {
  return new Promise((resolve, reject) => {
    const request = db.transaction(STORE, 'readonly').objectStore(STORE).count()
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error)
  })
}

function keep(db, records, target) {
  return new Promise((resolve, reject) => {
    // Setup checks the queue under the same transaction scope. A concurrent share either
    // lands first and prevents setup, or is refused without a write; so is one for a key that is gone.
    const tx = db.transaction([STORE, TEST], 'readwrite')
    const installation = tx.objectStore(TEST).count(INSTALLATION)
    const key = tx.objectStore(TEST).get(SHARE_KEY)
    let kept = false
    key.onsuccess = () => {
      kept = installation.result > 0 ? !!target.key && key.result?.id === target.key.id : !target.installed
      if (kept) for (const record of records) tx.objectStore(STORE).put(record)
    }
    tx.oncomplete = () => resolve(kept)
    tx.onerror = () => reject(tx.error)
    tx.onabort = () => reject(tx.error)
  })
}

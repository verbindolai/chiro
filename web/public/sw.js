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
/** How long a page waits for the server before the offline reader opens instead. */
const PATIENCE = 4000
const SHARE_PATH = '/inbox/shared'
const DB_NAME = 'chiro-shared'
const STORE = 'files'
/** At most this many files wait at once; a share past it keeps what fits. */
const MAX_WAITING = 50
/** chiro's own limit for one file in the inbox. */
const MAX_BYTES = 200 * 1024 * 1024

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
  const reader = request.mode === 'navigate' && url.pathname === READER
  if (!reader && (request.mode === 'navigate' || !assets.has(url.pathname))) return
  event.respondWith(serve(request, reader ? '/index.html' : url.pathname))
})

async function serve(request, path) {
  return await caches.match(path, { cacheName }).catch(() => undefined) ?? fetch(request)
}

/** A page of the archive from the server. Where it does not answer, the offline reader, if it is here. */
async function online(request) {
  const answer = fetch(request)
  const ready = async () => await caches.match('/index.html', { cacheName }) && await prepared()
  if (!(await ready().catch(() => false))) return answer
  const late = new Promise((resolve) => { setTimeout(resolve, PATIENCE) })
  const response = await Promise.race([answer, late]).catch(() => undefined)
  // A proxy in front of a server that is off answers for it.
  if (response && ![502, 503, 504].includes(response.status)) return response
  answer.catch(() => undefined)
  return Response.redirect(READER, 302)
}

function shareBlocked() {
  return new Response('Nothing was saved. Sharing pauses during offline setup. Open chiro online and add files from the Inbox.', {
    status: 409, headers: { 'Content-Type': 'text/plain; charset=utf-8' },
  })
}

/** The shared files kept, then the page that lists them, which says how many were not kept. */
async function receive(request) {
  let refused = 0
  try {
    if (await prepared()) return shareBlocked()
    const form = await request.formData()
    const files = form.getAll('files').filter((f) => typeof f !== 'string')
    const db = await open()
    try {
      let room = MAX_WAITING - (await waiting(db))
      const records = []
      for (const file of files) {
        if (file.size === 0 || file.size > MAX_BYTES || room <= 0) {
          refused++
          continue
        }
        room--
        records.push({ id: crypto.randomUUID(), name: file.name, type: file.type, size: file.size, added: Date.now(), file })
      }
      if (!(await keep(db, records))) return shareBlocked()
    } finally {
      db.close()
    }
  } catch {
    // A form that cannot be read, or storage that is full or off (a private window): the page says
    // that nothing was kept.
    return Response.redirect(`${SHARE_PATH}?failed=1`, 303)
  }
  return Response.redirect(refused > 0 ? `${SHARE_PATH}?refused=${refused}` : SHARE_PATH, 303)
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

function keep(db, records) {
  return new Promise((resolve, reject) => {
    // The test checks the queue under the same transaction scope. A concurrent
    // share either lands first and prevents setup, or is refused without a write.
    const tx = db.transaction([STORE, TEST], 'readwrite')
    const count = tx.objectStore(TEST).count()
    count.onsuccess = () => {
      if (!count.result) for (const record of records) tx.objectStore(STORE).put(record)
    }
    tx.oncomplete = () => resolve(count.result === 0)
    tx.onerror = () => reject(tx.error)
    tx.onabort = () => reject(tx.error)
  })
}

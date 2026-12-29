// The app's own files on this device, which the service worker (public/sw.js) keeps for a start
// without a network, and the channel that locks what other tabs have open.

import { installation, registerWorker, testRecord } from './shared.ts'

const PREFIX = 'chiro-shell-'

/** The active worker can still be the old share target while the offline reader installs. */
export async function activeReader(registration: ServiceWorkerRegistration) {
  const worker = registration.installing ?? registration.waiting ?? registration.active
  if (!worker) throw new Error('The offline reader is missing. Try again while connected.')
  if (worker.state !== 'activated') {
    await new Promise<void>((resolve, reject) => {
      const finish = (error?: string) => {
        clearTimeout(timer)
        worker.removeEventListener('statechange', changed)
        if (error) reject(new Error(error))
        else resolve()
      }
      const changed = () => {
        if (worker.state === 'activated') finish()
        if (worker.state === 'redundant') finish('The offline reader was replaced. Try again.')
      }
      const timer = setTimeout(() => finish('The offline reader did not finish updating. Try again while connected.'), 15_000)
      worker.addEventListener('statechange', changed)
      changed()
    })
  }
  return worker
}

async function askWorker(action: 'offline-size' | 'prepare-offline') {
  const registration = await navigator.serviceWorker.getRegistration('/') ?? await registerWorker()
  // An older build may already be waiting behind a long-lived Android app window.
  if (!registration.installing) await registration.update()
  const worker = await activeReader(registration)
  return new Promise<unknown>((resolve) => {
    const channel = new MessageChannel()
    function done(value: unknown) {
      channel.port1.close()
      clearTimeout(timer)
      resolve(value)
    }
    const timer = setTimeout(() => done(false), action === 'offline-size' ? 5000 : 120_000)
    channel.port1.onmessage = (event) => done(event.data)
    worker.postMessage(action, [channel.port2])
  })
}

export async function readerBytes() {
  const size = await askWorker('offline-size')
  if (typeof size !== 'number' || size <= 0) {
    throw new Error('This app build has no offline reader. Reopen chiro after updating the server.')
  }
  return size
}

/** Whether some complete build of the app is stored: the worker stores all of one or nothing. */
export async function readerInstalled() {
  for (const name of await caches.keys()) {
    if (name.startsWith(PREFIX) && await (await caches.open(name)).match('/index.html')) return true
  }
  return false
}

export async function installReader() {
  if (await askWorker('prepare-offline') !== true) {
    throw new Error('Could not store the complete app. Check free space and the connection, then reopen chiro.')
  }
}

/**
 * Stores the app again where a device holds offline documents without it: a browser can lose the one
 * and keep the other, and then nothing opens without a connection.
 */
export async function restoreReader() {
  if (!(await installation() ?? await testRecord()) || await readerInstalled()) return
  await installReader()
}

/** Removes the stored app, unless a sample or a device's copy still needs it. */
export async function clearShell() {
  if (await testRecord() || await installation()) return
  const keys = await caches.keys()
  await Promise.all(keys.filter((name) => name.startsWith(PREFIX)).map((name) => caches.delete(name)))
}

export const channelName = 'chiro-offline'

/**
 * `lock`: drop what is unlocked. `removed`: the sample is gone. `forgotten`: this device's copy and
 * registration are. `catalog`: the copy has another catalog.
 */
export type Signal = 'lock' | 'removed' | 'forgotten' | 'catalog'

/** Tells every reader of this browser, in this tab too. */
export function lockOtherReaders(signal: Signal = 'lock') {
  if (typeof BroadcastChannel === 'undefined') return
  const channel = new BroadcastChannel(channelName)
  channel.postMessage(signal)
  channel.close()
}

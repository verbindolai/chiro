// Pushes to this browser: chiro's server hands them to the browser's push service, encrypted, and the
// service worker (public/sw.js) shows them, with chiro closed too.

import { api } from './api.ts'
import { Sha256 } from './sha256.ts'
import type { PushDevice } from './types.ts'
import { fromB64url, toB64url } from './vaultkey.ts'
import { confirmTouch } from './webauthn.ts'

/** `home-screen`: an iPhone or iPad, where only an app on the home screen gets pushes. */
export type PushState = 'ready' | 'blocked' | 'unsupported' | 'home-screen'

/** The name the server lists a browser under: the start of its push address's SHA-256. */
export function deviceId(endpoint: string): string {
  return new Sha256().update(new TextEncoder().encode(endpoint)).hex().slice(0, 12)
}

/** Whether this browser can get pushes, and its id if it is subscribed. */
export async function pushHere(): Promise<{ state: PushState; id?: string }> {
  if (!('serviceWorker' in navigator) || !('PushManager' in window) || !('Notification' in window)) {
    const apple = /iPhone|iPad/.test(navigator.userAgent) || (/Mac/.test(navigator.userAgent) && navigator.maxTouchPoints > 1)
    return { state: apple ? 'home-screen' : 'unsupported' }
  }
  if (Notification.permission === 'denied') return { state: 'blocked' }
  const registration = await navigator.serviceWorker.getRegistration('/')
  const subscription = await registration?.pushManager.getSubscription()
  return { state: 'ready', id: subscription ? deviceId(subscription.endpoint) : undefined }
}

/** Asks for the browser's permission and a passkey, then has the server send pushes here. */
export async function turnOn(publicKey: string): Promise<PushDevice> {
  if ((await Notification.requestPermission()) !== 'granted') throw new Error('The browser did not allow notifications.')
  const manager = (await navigator.serviceWorker.ready).pushManager
  // One from before may be for another key (a server set up anew), and is not renewed with this one.
  await (await manager.getSubscription())?.unsubscribe()
  let subscription: PushSubscription
  try {
    // A new browser profile signs in to its push service first, which can take half a minute, or never end.
    subscription = await Promise.race([
      manager.subscribe({ userVisibleOnly: true, applicationServerKey: fromB64url(publicKey) }),
      new Promise<never>((_, reject) => { setTimeout(() => reject(new Error('timeout')), 60_000) }),
    ])
  } catch {
    throw new Error('The browser could not reach its push service. Try again with an internet connection.')
  }
  try {
    const confirm = await confirmTouch('pushes')
    return await api.post<PushDevice>('/api/push', {
      endpoint: subscription.endpoint,
      p256dh: toB64url(new Uint8Array(subscription.getKey('p256dh')!)),
      auth: toB64url(new Uint8Array(subscription.getKey('auth')!)),
      confirm,
    })
  } catch (e) {
    await subscription.unsubscribe()
    throw e
  }
}

/** Ends this browser's subscription, once the server sends nothing here any more. */
export async function turnOff(): Promise<void> {
  const registration = await navigator.serviceWorker.getRegistration('/')
  await (await registration?.pushManager.getSubscription())?.unsubscribe()
}

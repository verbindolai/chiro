// Whether the browser keeps this device's offline documents: the promise not to clear them by itself,
// without which none are stored, and how the app notices that they are gone all the same.

import { browserDisk } from './offlineDisk.ts'
import type { Installation } from './deviceMirrors.ts'
import { installation } from './shared.ts'

/**
 * Asks the browser not to delete chiro's data when space runs low; false when it will not promise.
 * Chrome answers without a question, and says yes to an installed app.
 */
export async function protectStorage(): Promise<boolean> {
  try {
    return await navigator.storage.persisted() || await navigator.storage.persist()
  } catch {
    return false
  }
}

/** Refuses to go on where the browser could delete the documents at any time. */
export async function requireProtection() {
  if (await protectStorage()) return
  throw new Error('This browser could delete your offline documents at any time, so chiro doesn’t store any here. Install chiro as an app, open it from its icon and try again.')
}

/** What stays behind when the documents go: which device this browser was. It says nothing about them. */
export type Mark = { id: string; vault: string }

// Not in the databases beside the documents: the browser clears those together with them.
const KEY = 'chiro.offline-device'

function mark(): Mark | undefined {
  try {
    const { id, vault } = JSON.parse(window.localStorage.getItem(KEY) ?? 'null') as Mark
    return id && vault ? { id, vault } : undefined
  } catch {
    return undefined
  }
}

/** Remembers that the documents of [id] are stored here. */
export function setMark({ id, vault }: Mark) {
  try {
    window.localStorage.setItem(KEY, JSON.stringify({ id, vault }))
  } catch {
    // Without it a loss looks like a device that was never set up.
  }
}

/** Before the owner's own removal, so that it never looks like a loss. */
export function dropMark() {
  try {
    window.localStorage.removeItem(KEY)
  } catch {
    // Nothing was remembered either.
  }
}

/**
 * The device whose documents were here and are gone without the owner's doing. Undefined too while
 * a setup or a removal runs, and where the storage cannot be read: that is no proof of a loss.
 */
export async function lostCopy(): Promise<Mark | undefined> {
  if (!navigator.locks) return
  return navigator.locks.request('chiro-device', { mode: 'shared', ifAvailable: true }, async (lock) => {
    if (!lock) return
    const [local, head] = await Promise.all([installation<Installation>(), browserDisk.head()])
    if (!local || head?.id !== local.id) return mark()
    // Set up before chiro remembered it.
    setMark(local)
  }).catch(() => undefined)
}

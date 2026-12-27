import { api, ApiError } from './api.ts'
import { browserDisk } from './offlineDisk.ts'
import { dropMark, lostCopy, setMark, type Mark } from './offlineKept.ts'
import { clearShell, lockOtherReaders } from './offlineShell.ts'
import { createCopy, narrowed, openCopy, type OpenCopy } from './offlineStore.ts'
import { secretFor } from './offlineTest.ts'
import { installation, removeInstallation } from './shared.ts'
import { getPasskeyWithSecret, toB64url } from './webauthn.ts'

export const devicesPath = '/api/device-mirrors'
/** `tiers`: those up to the limit that allowed offline copies when the owner confirmed; none from before they could say. */
export type Scope = { areas: string[]; tierLimit: string; originals: boolean; tiers?: string[] | null }
export type TierChoice = { id: string; name: string; offline?: boolean }

/** The tiers up to [limit] that allow offline copies now. */
export function offlineTiers(tiers: TierChoice[], limit: string) {
  return tiers.slice(0, tiers.findIndex((t) => t.id === limit) + 1).filter((t) => t.offline !== false)
}

/** What a device's selection holds now, and which tiers changed since its owner confirmed it. */
export function tierState(tiers: TierChoice[], { tierLimit, tiers: confirmed }: Scope) {
  const allowed = offlineTiers(tiers, tierLimit)
  return {
    held: allowed.filter((t) => !confirmed || confirmed.includes(t.id)),
    waiting: confirmed ? allowed.filter((t) => !confirmed.includes(t.id)) : [],
    stopped: tiers.filter((t) => t.offline === false && confirmed?.includes(t.id)),
  }
}
/** A complete copy as the device last reported it. */
export type Synced = { generation: string; at: string; documents: number; files: number; bytes: number }
export type Device = {
  id: string; name: string; scope: Scope; version: number; retired?: string | null; synced?: Synced | null
  /** Whether its browser promised to keep the documents, as of the last sync. */
  kept?: boolean | null
  /** When the device noticed that its browser had deleted them. */
  lost?: string | null
}
export type Devices = { vault: string | null; devices: Device[] }
export type Installation = { id: string; vault: string; keys: CryptoKeyPair; credential: string }
type Options = { vault: string; options: { ceremony: string; publicKey: Record<string, unknown> } }

/** One tab at a time writes the copy. */
export const SYNC_LOCK = 'chiro-offline-sync'

export const currentInstallation = () => installation<Installation>()

export async function registeredDevices() {
  const list = await api.get<Devices>(devicesPath)
  // Only an explicit retirement in the same vault permits automatic local removal.
  const local = await currentInstallation().catch(() => undefined)
  if (local && findDevice(local, list)?.retired) await forgetInstallation(local.id)
  return list
}

export function findDevice(local: Installation | undefined, list: Devices) {
  if (!local || local.vault !== list.vault) return
  return list.devices.find((device) => device.id === local.id)
}

/** What [lostCopy] finds, told to the server; nothing once the owner retired that device. */
export async function reportLoss(): Promise<Mark | undefined> {
  const lost = await lostCopy()
  if (!lost) return
  try {
    await api.post(`${devicesPath}/${encodeURIComponent(lost.id)}/lost`)
  } catch (e) {
    if (e instanceof ApiError && (e.status === 404 || e.status === 410)) {
      dropMark()
      return
    }
  }
  return lost
}

/** Removes this device's documents, their key and its registration from this browser. Needs no network. */
export async function forgetInstallation(id: string) {
  await navigator.locks.request('chiro-device', async () => {
    if ((await currentInstallation())?.id !== id) return
    // Every tab drops its key and stops its sync, which frees the lock below.
    lockOtherReaders('forgotten')
    await navigator.locks.request(SYNC_LOCK, async () => {
      dropMark()
      // The key goes first: whatever an interruption leaves after it cannot be read.
      await browserDisk.drop()
      await browserDisk.clear()
      await removeInstallation()
    })
    await clearShell()
    lockOtherReaders('forgotten')
  })
}

/**
 * Registers this device or changes its selection, with one touch of the passkey, which also opens the
 * device's copy: empty for a new device, and without what a narrower selection excludes for this one.
 */
export async function saveDevice(name: string, scope: Scope, credential: string, device?: Device): Promise<OpenCopy> {
  return navigator.locks.request('chiro-device', async () => {
    const local = await currentInstallation()
    if (local?.id !== device?.id) throw new Error('This device changed. Reload before continuing.')
    const keys = local?.keys ?? await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign', 'verify'])
    const publicKey = toB64url(await crypto.subtle.exportKey('spki', keys.publicKey))
    const id = local?.id ?? crypto.randomUUID()
    const proposed = { id, name, scope, publicKey, version: device?.version ?? 0, vault: local?.vault }
    const { vault, options } = await api.post<Options>(devicesPath + '/options', proposed)
    if (local && vault !== local.vault) throw new Error('The vault changed. Check this device before continuing.')
    const head = await browserDisk.head()
    const stored = head?.id === id
    if (stored && head.credential !== credential) {
      throw new Error('Another passkey opens the documents on this device. To change it, remove them and set this device up again.')
    }
    const proof = toB64url(await crypto.subtle.sign(
      { name: 'ECDSA', hash: 'SHA-256' }, keys.privateKey, new TextEncoder().encode('chiro device v1 ' + options.ceremony),
    ))
    // One prompt confirms the selection and opens the copy. Only the assertion goes to the server.
    const allowed = options.publicKey.allowCredentials as { id: string }[]
    if (!allowed.some((key) => key.id === credential)) throw new Error('This passkey is no longer registered.')
    const salt = stored ? head.salt : crypto.getRandomValues(new Uint8Array(32))
    const { credential: assertion, secret } = await getPasskeyWithSecret(
      { ...options.publicKey, allowCredentials: [{ type: 'public-key', id: credential }] },
      salt,
    )
    try {
      if (assertion.id !== credential || secret?.byteLength !== 32) {
        throw new Error('This passkey can’t unlock documents offline. Choose one that supports PRF.')
      }
      // Before the server learns of the change: a passkey that does not open the copy changes nothing.
      const open = stored ? await openCopy(browserDisk, location.origin, secret) : undefined
      const body = { change: { ...proposed, vault }, proof, confirm: { ceremony: options.ceremony, credential: assertion } }
      if (local) {
        await api.put<Device>(devicesPath + '/' + id, body)
        if (local.credential !== credential) await installation<Installation>({ update: { ...local, credential } })
      } else {
        // Save first so a lost response can be reconciled by id without creating a second registration.
        await installation<Installation>({ add: { id, vault, keys, credential } })
        await api.post<Device>(devicesPath, body)
      }
      if (!open) {
        const created = await createCopy(browserDisk, location.origin, { id, vault, credential, salt, rpId: options.publicKey.rpId as string }, secret)
        setMark({ id, vault })
        return created
      }
      // Another tab's sync still fetches for the selection that was: it stops first.
      lockOtherReaders()
      await navigator.locks.request(SYNC_LOCK, async () => {
        await open.reload()
        await open.commit(narrowed(open.catalog, scope))
        await open.collect()
      })
      return open
    } finally {
      if (secret) new Uint8Array(secret).fill(0)
    }
  })
}

/** The copy of a device that is registered and has none yet. */
export async function startCopy(rpId: string): Promise<OpenCopy> {
  const local = await currentInstallation()
  if (!local) throw new Error('This device is not set up.')
  const setup = { id: local.id, vault: local.vault, credential: local.credential, rpId, salt: crypto.getRandomValues(new Uint8Array(32)) }
  const created = await createCopy(browserDisk, location.origin, setup, await secretFor(setup))
  setMark(local)
  return created
}

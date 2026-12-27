// The server as a registered installation reaches it: signed in as the owner, and with a signature
// of the installation's own key, which no other browser with the same sign-in can give.

import { send, setCsrf } from './api.ts'
import { devicesPath, findDevice, type Devices, type Installation } from './deviceMirrors.ts'
import { SyncError, type Manifest, type Remote } from './offlineSync.ts'
import type { Session } from './types.ts'
import { toB64url } from './webauthn.ts'

/** An answer that takes longer is none; a file may take as long as it keeps coming. */
const PATIENCE = 60_000

const unreachable = () => new SyncError('unreachable', 'chiro cannot be reached. What is stored here still opens.')

/** The session's state now, or [SyncError] `unreachable`. */
export async function sessionNow(signal?: AbortSignal): Promise<Session> {
  const response = await ask('GET', '/api/session', undefined, { signal })
  if (!response.ok) throw unreachable()
  const session = await response.json().catch(() => {
    // A login page of a network in between, not chiro.
    throw unreachable()
  }) as Session
  setCsrf(session.csrf ?? null)
  return session
}

async function ask(method: string, path: string, body?: unknown, options: { headers?: Record<string, string>; signal?: AbortSignal } = {}) {
  const late = new AbortController()
  const timer = setTimeout(() => late.abort(), PATIENCE)
  try {
    return await send(method, path, body, { ...options, signal: options.signal ? AbortSignal.any([options.signal, late.signal]) : late.signal })
  } catch (e) {
    options.signal?.throwIfAborted()
    if (e instanceof TypeError || late.signal.aborted) throw unreachable()
    throw e
  } finally {
    clearTimeout(timer)
  }
}

/** Ends with an error when nothing comes for a while, or the connection breaks. */
function watched(body: ReadableStream<Uint8Array>): ReadableStream<Uint8Array> {
  const reader = body.getReader()
  return new ReadableStream<Uint8Array>({
    async pull(controller) {
      let timer: ReturnType<typeof setTimeout> | undefined
      try {
        const late = new Promise<never>((_, reject) => { timer = setTimeout(() => reject(unreachable()), PATIENCE) })
        const { done, value } = await Promise.race([reader.read(), late])
        if (done) controller.close()
        else controller.enqueue(value)
      } catch (e) {
        void reader.cancel().catch(() => undefined)
        controller.error(e instanceof TypeError ? unreachable() : e)
      } finally {
        clearTimeout(timer)
      }
    },
    cancel: (reason) => reader.cancel(reason),
  }, { highWaterMark: 0 })
}

/** Connects [local] for one sync. */
export async function connect(local: Installation, signal: AbortSignal): Promise<Remote> {
  const session = await sessionNow(signal)
  if (!session.signedIn) throw signedOut()
  const base = `${devicesPath}/${encodeURIComponent(local.id)}`
  let proof = ''

  async function prove() {
    const { challenge } = await (await checked(ask('POST', base + '/challenge', {}, { signal }))).json() as { challenge: string }
    const text = `chiro device sync v1 ${local.vault} ${local.id} ${challenge}`
    const signature = toB64url(await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, local.keys.privateKey, new TextEncoder().encode(text)))
    const answer = await checked(ask('POST', base + '/proof', { challenge, signature }, { signal }))
    proof = ((await answer.json()) as { proof: string }).proof
  }

  let proving: Promise<void> | undefined

  async function request(method: string, path: string, body?: unknown, from: AbortSignal = signal): Promise<Response> {
    for (let again = false; ; again = true) {
      if (!proof) await (proving ??= prove().finally(() => { proving = undefined }))
      const used = proof
      const response = await ask(method, base + path, body, { headers: { 'X-Chiro-Device-Proof': used }, signal: from })
      // The proof ran out, the server restarted, or the selection changed: one more signature.
      if (response.status !== 412 || again) return checked(Promise.resolve(response))
      if (proof === used) proof = ''
    }
  }

  async function checked(answer: Promise<Response>): Promise<Response> {
    const response = await answer
    if (response.ok) return response
    const text = await response.json().then((e: { error?: string }) => e.error, () => undefined)
    switch (response.status) {
      case 401: throw signedOut()
      case 404: throw new SyncError('unknown', 'The server doesn’t know this device anymore.')
      case 410: {
        // Only the vault this copy came from may end it.
        const list = await (await checked(ask('GET', devicesPath, undefined, { signal }))).json() as Devices
        if (findDevice(local, list)?.retired) throw new SyncError('retired', 'This device was retired.')
        throw new SyncError('unknown', 'The server doesn’t know this device anymore.')
      }
      case 409: throw new SyncError('changed', text ?? 'The vault is changing. Try again in a moment.')
      default:
        if (response.status >= 500) throw unreachable()
        throw new SyncError('refused', text ?? `The server refused the sync (${response.status}).`)
    }
  }

  return {
    async manifest(known) {
      const response = await request('GET', '/manifest' + (known ? '?generation=' + encodeURIComponent(known) : ''))
        .catch((e: unknown) => {
          // Not a document that changed: the server cannot tell what belongs to the selection.
          if (e instanceof SyncError && e.problem === 'changed') throw new SyncError('refused', e.message)
          throw e
        })
      return await response.json().catch(() => { throw unreachable() }) as Manifest | { generation: string; unchanged: true }
    },
    async file(document, from) {
      const response = await request('GET', `/files/${encodeURIComponent(document.id)}?sha256=${document.sha256}`, undefined, from)
      return watched(response.body ?? new Blob([]).stream())
    },
    async acknowledge(generation) {
      const kept = await navigator.storage.persisted().catch(() => false)
      await request('POST', '/ack', { generation, kept })
    },
  }
}

const signedOut = () => new SyncError('signedOut', 'Sign in to sync. You can still open the documents on this device.')

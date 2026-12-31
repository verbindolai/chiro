import { type ReactNode, useState } from 'react'
import { api, message } from './api.ts'
import { relative } from './format.ts'
import { useFlight, useLoad, useRemembered } from './hooks.ts'
import type { PushDevice, PushView } from './types.ts'
import { ConfirmButton, ErrorBox, Loading, Notice } from './ui.tsx'
import { passkeyError } from './webauthn.ts'
import { pushHere, turnOff, turnOn } from './webpush.ts'

const HINT = 'chiro.pushes.hint'

type Said = { kind: 'ok' | 'error'; text: string }

/** Pushes, on the Server page and in the setup: the browsers that get them, and turning them on in this one. */
export function Pushes({ onChanged }: { onChanged?: () => void }) {
  const pushes = useLoad(() => api.get<PushView>('/api/push'), [])
  const here = useLoad(pushHere, [])
  const [, rememberHint] = useRemembered(HINT, 'shown', ['shown', 'hidden'])
  const [said, setSaid] = useState<Said | null>(null)
  const [busy, run] = useFlight()

  async function act(change: () => Promise<string>) {
    setSaid(null)
    await run(async () => {
      try {
        setSaid({ kind: 'ok', text: await change() })
      } catch (e) {
        setSaid({ kind: 'error', text: problem(e) })
      }
      pushes.reload()
      here.reload()
      onChanged?.()
    })
  }

  if (pushes.error) return <ErrorBox error={pushes.error} onRetry={pushes.reload} />
  if (!pushes.data || !here.data) return <Loading />
  const { publicKey, devices } = pushes.data
  const { id, state } = here.data
  const mine = devices.find((d) => d.id === id && !d.ended)
  const test = (d: PushDevice) =>
    act(async () => (await api.post<{ message?: string }>(`/api/push/${d.id}/test`)).message ?? 'Sent.')
  const remove = (d: PushDevice) =>
    act(async () => {
      const done = await api.del<{ message?: string }>(`/api/push/${d.id}`)
      if (d.id === id) {
        await turnOff()
        // Turned off on purpose: the Overview does not offer them here again.
        rememberHint('hidden')
      }
      return done.message ?? 'Removed.'
    })

  let start: ReactNode = null
  if (state === 'home-screen') start = <p>To get pushes on this device, add chiro to the home screen and open it from there.</p>
  else if (state === 'unsupported') start = <p className="muted">This browser can’t receive pushes.</p>
  else if (state === 'blocked') start = <p>This browser blocks notifications from chiro. Allow them in its settings for this site, then reload the page.</p>
  else if (!mine) {
    start = (
      <p>
        <button type="button" disabled={busy} onClick={() => void act(async () => `${(await turnOn(publicKey)).name} gets pushes now.`)}>
          {busy ? 'Turning on…' : 'Turn on in this browser'}
        </button>
      </p>
    )
  }
  return (
    <>
      {start}
      {said && (said.kind === 'ok' ? <Notice kind="ok" onClose={() => setSaid(null)}>{said.text}</Notice> : <ErrorBox error={said.text} onClose={() => setSaid(null)} />)}
      {devices.length > 0 && (
        <table className="list compact phone-cards one-action">
          <tbody>
            {devices.map((d) => (
              <tr key={d.id}>
                <td>
                  {d.name}
                  {d === mine && <div className="muted">This browser</div>}
                </td>
                <td title={d.ended ?? d.added}>
                  {d.ended ? `takes no pushes since ${relative(d.ended)}: turn them on there again` : `turned on ${relative(d.added)}`}
                </td>
                <td className="actions">
                  {!d.ended && (
                    <button type="button" className="ghost" disabled={busy} onClick={() => void test(d)}>
                      Send a test
                    </button>
                  )}
                  <ConfirmButton label="Remove" title={`Stop pushes to ${d.name}?`} confirm="Remove" className="ghost" onConfirm={() => remove(d)} />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  )
}

/** On the Overview: offers pushes on a device that gets none, until they are on there or the owner says no. */
export function PushHint({ onChanged }: { onChanged: () => void }) {
  const pushes = useLoad(() => api.get<PushView>('/api/push'), [])
  const here = useLoad(pushHere, [])
  const [hint, remember] = useRemembered(HINT, 'shown', ['shown', 'hidden'])
  const [name, setName] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()

  if (name) return <Notice kind="ok" onClose={() => setName(null)}>{name} gets pushes now.</Notice>
  if (hint === 'hidden' || !pushes.data || !here.data) return null
  const { publicKey, devices } = pushes.data
  const { id, state } = here.data
  if ((state !== 'ready' && state !== 'home-screen') || devices.some((d) => d.id === id && !d.ended)) return null

  const on = () =>
    run(async () => {
      setError(null)
      try {
        setName((await turnOn(publicKey)).name)
        // With the message closed, this device counts as on and is not offered them again.
        pushes.reload()
        here.reload()
        onChanged()
      } catch (e) {
        setError(problem(e))
      }
    })
  return (
    <div className="surface push-hint" role="group" aria-label="Pushes">
      <p>
        {state === 'ready'
          ? 'Get a push on this device when something needs you.'
          : 'To get a push on this device when something needs you, add chiro to the home screen and open it from there.'}
      </p>
      <div className="push-hint-actions">
        <button type="button" className="ghost" disabled={busy} onClick={() => remember('hidden')}>
          Not now
        </button>
        {state === 'ready' && (
          <button type="button" disabled={busy} onClick={() => void on()}>
            {busy ? 'Turning on…' : 'Turn on'}
          </button>
        )}
      </div>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
    </div>
  )
}

const problem = (e: unknown) => (e instanceof DOMException ? passkeyError(e) : message(e))

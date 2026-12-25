import { type ReactNode, useMemo, useState } from 'react'
import { api, message } from './api.ts'
import { relative } from './format.ts'
import { useFlight, useLoad } from './hooks.ts'
import { KeyField } from './keys.tsx'
import { isPushToken, NTFY_TOKEN } from './pushtoken.ts'
import type { PushDevice, PushView, ServerView } from './types.ts'
import { ConfirmButton, ErrorBox, Loading, Notice } from './ui.tsx'
import { passkeyError } from './webauthn.ts'
import { pushHere, turnOff, turnOn } from './webpush.ts'

/** Pushes, on the Server page and in the setup's phone step: to the browsers that have them on, and through ntfy. */
export function Pushes({ server, onChanged }: { server: ServerView; onChanged: () => void }) {
  const ntfy = server.services.find((s) => s.id === 'pushes')?.source != null
  return (
    <>
      <Browsers onChanged={onChanged} />
      {ntfy ? (
        <>
          <h3>ntfy</h3>
          <Ntfy server={server} on onChanged={onChanged} />
        </>
      ) : (
        <details className="setup-how">
          <summary>Use the ntfy app instead</summary>
          <Ntfy server={server} on={false} onChanged={onChanged} />
        </details>
      )}
    </>
  )
}

type Said = { kind: 'ok' | 'error'; text: string }

/** The browsers that get pushes, and turning them on in this one. */
function Browsers({ onChanged }: { onChanged: () => void }) {
  const pushes = useLoad(() => api.get<PushView>('/api/push'), [])
  const here = useLoad(pushHere, [])
  const [said, setSaid] = useState<Said | null>(null)
  const [busy, run] = useFlight()

  async function act(change: () => Promise<string>) {
    setSaid(null)
    await run(async () => {
      try {
        setSaid({ kind: 'ok', text: await change() })
      } catch (e) {
        setSaid({ kind: 'error', text: e instanceof DOMException ? passkeyError(e) : message(e) })
      }
      pushes.reload()
      here.reload()
      onChanged()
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
      if (d.id === id) await turnOff()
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
      {said && (said.kind === 'ok' ? <Notice kind="ok">{said.text}</Notice> : <ErrorBox error={said.text} />)}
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

/** Pushes through an ntfy server: how to set them up, or a test, and the token. */
function Ntfy({ server, on, onChanged }: { server: ServerView; on: boolean; onChanged: () => void }) {
  const store = server.keys.store
  // The list holds only the keys that are set: an unset token is just its name.
  const token = server.keys.secrets.find((k) => k.name === NTFY_TOKEN) ?? { name: NTFY_TOKEN }
  const [pushed, setPushed] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [tokenSaid, setTokenSaid] = useState<string | null>(null)
  const [busy, run] = useFlight()
  // A topic nobody can guess, made here: on ntfy.sh, whoever knows a topic's name can read it.
  const topic = useMemo(() => {
    const bytes = crypto.getRandomValues(new Uint8Array(15))
    return 'chiro-' + Array.from(bytes, (b) => 'abcdefghijkmnpqrstuvwxyz23456789'[b % 32]).join('')
  }, [])

  async function test() {
    setPushed(null)
    setError(null)
    await run(async () => {
      try {
        setPushed((await api.post<{ message?: string }>('/api/setup/test-push')).message ?? 'Sent.')
      } catch (e) {
        setError(message(e))
      }
    })
  }

  return (
    <>
      {on ? (
        <>
          <p>
            <button type="button" disabled={busy} onClick={() => void test()}>
              Send a test push
            </button>
          </p>
          {pushed && <Notice kind="ok">{pushed}</Notice>}
          {error && <ErrorBox error={error} />}
        </>
      ) : (
        <ol className="setup-how-list">
          <li>Install the ntfy app on the phone (Android or iOS).</li>
          <li>
            Choose a topic name that nobody can guess, such as <code>{topic}</code>. Anyone who knows it can read your pushes.
          </li>
          <li>
            Set <code>CHIRO_NTFY_URL=https://ntfy.sh/{topic}</code> in <code>.env</code> and run{' '}
            <code className="nowrap">docker compose up -d</code>.
          </li>
          <li>Subscribe to the topic in the app, then come back here to send a test push.</li>
        </ol>
      )}
      {isPushToken(NTFY_TOKEN, server) && (
        <div className="setup-token">
          <KeyField
            secret={token}
            store={store}
            label="ntfy token"
            help="Only needed if your ntfy server uses accounts."
            onChanged={(said) => {
              setTokenSaid(said)
              onChanged()
            }}
          />
          {store.state !== 'ready' && !token.source && <p className="muted small">You need the master key to save it here.</p>}
          {tokenSaid && (
            <p className="muted small" role="status">
              {tokenSaid}
            </p>
          )}
        </div>
      )}
    </>
  )
}

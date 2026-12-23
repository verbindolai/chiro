import { useMemo, useState } from 'react'
import { api, message } from './api.ts'
import { useFlight } from './hooks.ts'
import { KeyField } from './keys.tsx'
import { isPushToken, NTFY_TOKEN } from './pushtoken.ts'
import type { ServerView } from './types.ts'
import { ErrorBox, Notice } from './ui.tsx'

/** Pushes to the phone, on the Server page and in the setup's phone step: how to set them up, or a test, and the token. */
export function Pushes({ server, onChanged }: { server: ServerView; onChanged: () => void }) {
  const on = server.services.find((s) => s.id === 'pushes')?.state === 'on'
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

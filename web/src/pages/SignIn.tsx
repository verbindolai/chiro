import { useState } from 'react'
import { api, message } from '../api.ts'
import { count } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { HttpsHelp } from '../https.tsx'
import { Wordmark } from '../icons.tsx'
import type { Session } from '../types.ts'
import { ErrorBox } from '../ui.tsx'
import { countShared } from '../shared.ts'
import { passkeyError, passkeysAvailable, getPasskey } from '../webauthn.ts'

type Options = { ceremony: string; publicKey: Record<string, unknown> }

/** What a browser that is not signed in sees: the passkey sign-in, or why it is not possible. Nothing of the vault. */
export default function SignIn({ session, onSignedIn }: { session: Session; onSignedIn: () => void }) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const state = session.passkeys
  const browserProblem = passkeysAvailable()
  const elsewhere = state?.origin && state.origin !== window.location.origin ? state.origin : null
  // Files another app shared with chiro wait in this browser for the sign-in; they are its own, not the vault's.
  const shared = useLoad(() => countShared(), []).data ?? 0

  async function signIn() {
    setBusy(true)
    setError(null)
    try {
      const options = await api.post<Options>('/api/passkeys/login/options')
      const credential = await getPasskey(options.publicKey)
      await api.post('/api/passkeys/login', { ceremony: options.ceremony, credential })
      onSignedIn()
    } catch (e) {
      setError(e instanceof DOMException ? passkeyError(e) : message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <main className="sign-in">
      <h1>
        <Wordmark />
      </h1>
      {elsewhere ? (
        <p className="lead">
          Your passkey only works at chiro’s own address. Sign in at <a href={elsewhere}>{elsewhere}</a>.
        </p>
      ) : !state?.ready ? (
        <HttpsHelp reason={state?.message} />
      ) : browserProblem && !window.isSecureContext ? (
        <HttpsHelp />
      ) : browserProblem ? (
        <p className="lead">{browserProblem}</p>
      ) : !state.enrolled ? (
        <>
          <p className="lead">There is no passkey yet.</p>
          <p>Run this on the server, in the folder with <code>compose.yaml</code>:</p>
          <pre>docker compose exec chiro chiro passkeys enroll /vault --name "Laptop"</pre>
          <p>
            Then open the link it prints in this browser within ten minutes.
          </p>
        </>
      ) : (
        <>
          {shared > 0 && (
            <p>
              {count(shared, 'shared file waits', 'shared files wait')} in this browser. After you sign in, you can add{' '}
              {shared === 1 ? 'it' : 'them'} to the inbox.
            </p>
          )}
          <p>
            <button className="primary" disabled={busy} onClick={() => void signIn()}>
              Sign in with a passkey
            </button>
          </p>
          {error && <ErrorBox error={error} onClose={() => setError(null)} />}
          <p className="muted">
            Lost all your passkeys? Run <code>chiro passkeys enroll /vault</code> on the server to create a new one.
          </p>
        </>
      )}
    </main>
  )
}

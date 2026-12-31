import { useState } from 'react'
import { api, message } from '../api.ts'
import { Wordmark } from '../icons.tsx'
import { useLocation } from '../router.ts'
import { ErrorBox } from '../ui.tsx'
import { createPasskey, passkeyError, passkeysAvailable } from '../webauthn.ts'

type Options = { ceremony: string; publicKey: Record<string, unknown>; name?: string | null }

/**
 * The link `chiro passkeys enroll` prints: it makes a passkey in this browser, once,
 * within ten minutes, and signs it in. Opening the link spends nothing; only the passkey does.
 */
export default function Enroll({ onSignedIn }: { onSignedIn: () => void }) {
  const { query } = useLocation()
  const code = query.get('code') ?? ''
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const problem = passkeysAvailable()

  async function enroll() {
    setBusy(true)
    setError(null)
    try {
      const options = await api.post<Options>('/api/passkeys/enroll/options', { code })
      const credential = await createPasskey(options.publicKey)
      await api.post('/api/passkeys/enroll', { ceremony: options.ceremony, code, credential, name: options.name })
      window.history.replaceState(null, '', '/')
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
      <p className="lead">Create a passkey for this device.</p>
      {problem ? (
        <ErrorBox error={problem} />
      ) : !code ? (
        <div className="notice error" role="alert">
          <span>
            This link has no code. Create a new one on the server: <code>chiro passkeys enroll /vault</code>.
          </span>
        </div>
      ) : (
        <>
          <p>
            You use it to sign in, for example with Face ID, a fingerprint, Windows Hello or a security key.
          </p>
          <p>
            <button className="primary" disabled={busy} onClick={() => void enroll()}>
              Create a passkey
            </button>
          </p>
        </>
      )}
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
    </main>
  )
}

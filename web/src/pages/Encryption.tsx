import { useState } from 'react'
import { api } from '../api.ts'
import { GUIDE } from '../docs.ts'
import { failure, tierWords } from '../encryption.ts'
import { count, formatDate } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { PlanCard } from '../planview.tsx'
import type { EncryptionView, PlanView, UnlockPasskey, WrapView } from '../types.ts'
import { ActionBar, ConfirmButton, Copy, DocsLink, ErrorBox, FormPage, Link, Loading, Notice, PageHeader } from '../ui.tsx'
import { lock } from '../unlock.ts'
import { TestRecoveryKey, UnlockDialog } from '../unlockview.tsx'
import { fromB64url, wrap } from '../vaultkey.ts'
import { getPasskeyWithSecret } from '../webauthn.ts'

/** Where encryption stands: its documents, keys and passkeys. It is turned on in the tiers, on the Policies page. */
export default function Encryption() {
  const view = useLoad(() => api.get<EncryptionView>('/api/encryption'), [])
  if (view.error && !view.data) return <ErrorBox error={view.error} onRetry={view.reload} />
  if (!view.data) return <Loading />
  const v = view.data

  return (
    <FormPage
      header={
        <PageHeader
          title="Encryption"
          description={
            <>
              Encrypted documents can only be opened by you, not by the server. You set it up under{' '}
              <Link to="/policies">Policies</Link>.
            </>
          }
          docs={GUIDE.encryption}
        />
      }
    >
      {v.problem && (
        <Notice kind="error">
          {v.problem} You can still open every encrypted file with the recovery key. <Link to="/doctor">Doctor</Link> shows what to
          do.
        </Notice>
      )}
      {v.enabled ? <On view={v} reload={view.reload} /> : <Off view={v} />}
    </FormPage>
  )
}

function Off({ view }: { view: EncryptionView }) {
  const tiers = tierWords(view.tiers)
  return (
    <section className="panel">
      <h2>Off</h2>
      <p>
        Your documents are normal files on the server’s disk. If you turn encryption on, the {count(view.inTiers, 'document')} in{' '}
        {tiers} can only be opened with your passkey or a recovery key. <DocsLink to={GUIDE.encryptionBefore}>What to know before</DocsLink>
        </p>
      {view.encrypted > 0 && (
        <Notice kind="warn">
          {count(view.encrypted, 'document')} {view.encrypted === 1 ? 'is' : 'are'} encrypted, but the encryption settings are missing.
          Restore encryption.yaml from a backup before you turn encryption on again, because a new key can’t open them.
        </Notice>
      )}
    </section>
  )
}

function On({ view, reload }: { view: EncryptionView; reload: () => void }) {
  const [adding, setAdding] = useState<UnlockPasskey | null>(null)
  const [plan, setPlan] = useState<PlanView | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  /** What came of a change to a passkey, said beside the passkeys. */
  const [passkeyNotice, setPasskeyNotice] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const tiers = tierWords(view.tiers)
  const none = view.wraps.filter((w) => w.here).length === 0

  async function act(run: () => Promise<string | void>) {
    setBusy(true)
    setError(null)
    setNotice(null)
    try {
      const said = await run()
      if (said) setNotice(said)
      reload()
    } catch (e) {
      setError(failure(e))
    } finally {
      setBusy(false)
    }
  }

  const propose = (kind: 'settle' | 'decrypt') =>
    act(async () => {
      setPlan(await api.post<PlanView>('/api/encryption/plan', { kind }))
    })

  /** Null when [p] can unlock now, else what went wrong. */
  async function letUnlock(p: UnlockPasskey, identity: string): Promise<string | null> {
    setPasskeyNotice(null)
    try {
      // One touch does both: chiro checks it, so that a session alone lets no passkey in, and it gives the secret.
      const start = await api.post<{ ceremony: string; publicKey: Record<string, unknown> }>('/api/encryption/passkeys/options', {})
      const touch = await getPasskeyWithSecret(
        { ...start.publicKey, allowCredentials: [{ type: 'public-key', id: p.credential }] },
        fromB64url(view.prfSalt!),
      )
      if (!touch.secret) {
        throw new Error(`“${p.name}” can’t unlock documents in this browser. You can still sign in with it.`)
      }
      const wrapped = await wrap(identity, touch.secret, view.prfSalt!, view.recipient!, touch.credential.id as string)
      await api.post('/api/encryption/passkeys', { ceremony: start.ceremony, credential: touch.credential, ...wrapped })
      setPasskeyNotice(`“${p.name}” can unlock now.`)
      reload()
      return null
    } catch (e) {
      return failure(e)
    }
  }

  const stop = (w: Pick<WrapView, 'credential' | 'name'>) =>
    act(async () => {
      setPasskeyNotice(null)
      await api.del(`/api/encryption/passkeys/${w.credential}`)
      setPasskeyNotice(`“${w.name}” can no longer unlock.`)
    })

  const inTrash = view.plainInTrash ?? 0
  const filedPlain = view.plain - inTrash

  return (
    <>
      {notice && <Notice kind="ok">{notice}</Notice>}
      {error && <ErrorBox error={error} />}
      <section className="panel">
        <h2>On</h2>
        <p>
          Since {formatDate(view.created)}.{' '}
          {view.inTiers === 0
            ? `No document is in ${tiers} yet.`
            : filedPlain === 0
              ? `All ${count(view.inTiers, 'document')} in ${tiers} ${view.inTiers === 1 ? 'is' : 'are'} encrypted.`
              : `${filedPlain} of ${count(view.inTiers, 'document')} in ${tiers} ${filedPlain === 1 ? 'is' : 'are'} not encrypted yet.`}
          {inTrash > 0 &&
            ` ${count(inTrash, 'document')} of ${tiers} in the trash ${inTrash === 1 ? 'is' : 'are'} not encrypted.`}
          {view.outside > 0 &&
            ` ${count(view.outside, 'encrypted document')} ${view.outside === 1 ? 'is' : 'are'} in a tier that is not encrypted. AI clients can’t see ${view.outside === 1 ? 'it' : 'them'} until you decrypt ${view.outside === 1 ? 'it' : 'them'}.`}
        </p>
        <p>
          New documents in {tiers} are encrypted when you file them. To move one to a tier without encryption, you have to unlock it.
        </p>
        {(view.plain > 0 || view.outside > 0) && !plan && (
          <ActionBar>
            <button type="button" className="primary" disabled={busy} onClick={() => void propose('settle')}>
              {view.outside === 0 ? 'Encrypt them…' : 'Fix this…'}
            </button>
          </ActionBar>
        )}
        {plan && (
          <PlanCard
            plan={plan}
            onDone={(outcome, said) => {
              setPlan(null)
              setNotice(outcome === 'applied' ? (said ?? 'Applied.') : 'Plan rejected; nothing changed.')
              reload()
            }}
          />
        )}
        <p className="muted">
          Public key <code>{view.recipient}</code> <Copy text={view.recipient ?? ''} />
        </p>
      </section>

      <section className="panel">
        <h2>Passkeys that unlock</h2>
        {none && (
          <Notice kind="warn">
            No passkey can unlock at the moment. Choose “Let this passkey unlock…” and enter the recovery key.
          </Notice>
        )}
        {passkeyNotice && <Notice kind="ok">{passkeyNotice}</Notice>}
        <table className="list compact phone-cards">
          <tbody>
            {view.passkeys.map((p) => (
              <tr key={p.credential}>
                <td>
                  {p.name} {p.current && <span className="flag">signed in with this</span>}
                </td>
                <td>{p.unlocks ? 'can unlock' : 'can’t unlock yet'}</td>
                <td className="actions">
                  {p.unlocks ? (
                    <ConfirmButton
                      label="Stop unlocking"
                      title={`Stop ${p.name} from unlocking?`}
                      confirm="Stop it"
                      className="ghost"
                      onConfirm={() => stop(p)}
                    >
                      <p>You can still sign in with it.</p>
                      <p>
                        Someone who has this passkey and an old backup could still open documents from that backup.{' '}
                        <DocsLink to={GUIDE.lostDevice}>If it was lost or stolen</DocsLink>
                      </p>
                    </ConfirmButton>
                  ) : (
                    <button
                      type="button"
                      disabled={busy || !view.rpId}
                      title={view.rpId ? undefined : 'Passkeys need an https address'}
                      onClick={() => setAdding(p)}
                    >
                      Let this passkey unlock…
                    </button>
                  )}
                </td>
              </tr>
            ))}
            {view.wraps
              .filter((w) => !w.here)
              .map((w) => (
                <tr key={`${w.rp}:${w.credential}`}>
                  <td>{w.name}</td>
                  <td>
                    added {formatDate(w.added)} for {w.rp}, doesn’t work at this address
                  </td>
                  <td className="actions">
                    <ConfirmButton label="Remove" title={`Remove ${w.name}?`} confirm="Remove it" className="ghost" onConfirm={() => stop(w)}>
                      <p>This passkey can no longer unlock at {w.rp}.</p>
                    </ConfirmButton>
                  </td>
                </tr>
              ))}
          </tbody>
        </table>
        {adding && (
          <UnlockDialog
            title={`Let ${adding.name} unlock?`}
            confirm={`Continue with ${adding.name}`}
            view={view}
            onKey={(identity) => letUnlock(adding, identity)}
            onClose={() => setAdding(null)}
            then={<p>Unlocked. Now confirm with the passkey “{adding.name}”.</p>}
          >
            <p>First unlock with {none ? 'the recovery key' : 'a passkey that already can, or with the recovery key'}. Then confirm with “{adding.name}”.</p>
          </UnlockDialog>
        )}
        <p className="muted">
          If you lost a device, stop its passkey here. <DocsLink to={GUIDE.lostDevice}>What else to do</DocsLink>
        </p>
      </section>

      <section className="panel">
        <h2>Recovery key</h2>
        <p>
          You saved it as 24 words or as a file when you turned encryption on. chiro has no copy and can’t show it again. You can
          use it to unlock if no passkey works, or to <DocsLink to={GUIDE.withoutChiro}>open your documents without chiro</DocsLink>. Test it now and then, so that you know your copy is right.
        </p>
        <TestRecoveryKey view={view} />
      </section>

      <section className="panel">
        <h2>Turn off</h2>
        {view.encrypted > 0 ? (
          <>
            <p>
              {count(view.encrypted, 'document')} {view.encrypted === 1 ? 'is' : 'are'} encrypted, including the trash. You have to decrypt them before you can turn encryption off.
            </p>
            {!plan && (
              <button type="button" disabled={busy} onClick={() => void propose('decrypt')}>
                Decrypt all {view.encrypted}…
              </button>
            )}
          </>
        ) : (
          <>
            <p>No document is encrypted. If you turn encryption on again later, you get a new recovery key.</p>
            <ConfirmButton
              label="Turn encryption off"
              title="Turn encryption off?"
              confirm="Turn it off"
              onConfirm={() =>
                act(async () => {
                  await api.post('/api/encryption/off')
                  lock()
                })
              }
            >
              <p>New documents in {tiers} are no longer encrypted. Keep your recovery key if you have backups with encrypted documents.</p>
            </ConfirmButton>
          </>
        )}
      </section>
    </>
  )
}

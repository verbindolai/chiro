import { useState, type ReactNode } from 'react'
import { api } from '../api.ts'
import { GUIDE } from '../docs.ts'
import { cannotTurnOn, failure, tierWords } from '../encryption.ts'
import { EncryptionSetup } from '../encryptionsetup.tsx'
import { count, formatDate } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { PlanCard } from '../planview.tsx'
import type { EncryptionView, PlanView, UnlockPasskey, WrapView } from '../types.ts'
import { Icon } from '../icons.tsx'
import { ConfirmButton, ConfirmDialog, DocsLink, ErrorBox, FoldRow, FormPage, Link, Loading, Menu, Notice, PageHeader, StateHead } from '../ui.tsx'
import { lock } from '../unlock.ts'
import { TestRecoveryKey, UnlockDialog } from '../unlockview.tsx'
import { fromB64url, wrap } from '../vaultkey.ts'
import { getPasskeyWithSecret, passkeysAvailable } from '../webauthn.ts'

/** Where encryption stands: its documents, keys and passkeys, and the switch. Which tiers it covers is set on the Policies page. */
export default function Encryption() {
  const view = useLoad(() => api.get<EncryptionView>('/api/encryption'), [])
  const [turningOn, setTurningOn] = useState(false)
  const [notice, setNotice] = useState<string | null>(null)
  if (view.error && !view.data) return <ErrorBox error={view.error} onRetry={view.reload} />
  if (!view.data) return <Loading />
  const v = view.data

  if (turningOn) {
    return (
      <EncryptionSetup
        view={v}
        onCancel={() => setTurningOn(false)}
        onDone={(said) => {
          setTurningOn(false)
          setNotice(said)
          view.reload()
          window.scrollTo({ top: 0 })
        }}
      />
    )
  }

  const notices = (
    <>
      {notice && <Notice kind="ok" onClose={() => setNotice(null)}>{notice}</Notice>}
      {v.problem && (
        <Notice kind="error">
          {v.problem} You can still open every encrypted file with the recovery key. <Link to="/doctor">Doctor</Link> shows what to
          do.
        </Notice>
      )}
    </>
  )
  // What the setup said holds until the next change.
  const changed = () => {
    setNotice(null)
    view.reload()
  }
  if (v.enabled) return <On view={v} reload={changed} notices={notices} />
  return (
    <FormPage header={<PageHeader title="Encryption" docs={GUIDE.encryption} />}>
      {notices}
      <Off view={v} onTurnOn={() => setTurningOn(true)} />
    </FormPage>
  )
}

function Off({ view, onTurnOn }: { view: EncryptionView; onTurnOn: () => void }) {
  const why = view.problem ? null : cannotTurnOn(view, passkeysAvailable())
  return (
    <>
      <StateHead
        icon="lock"
        kind="off"
        title="Encryption is off"
        line={
          view.tiers.length === 0 ? (
            <>
              No tier is set to be encrypted. Choose one under <Link to="/policies">Policies</Link>.
            </>
          ) : (
            <>
              For documents in {tierWords(view.tiers)}. <Link to="/policies">Change tiers</Link>
              {why && <div>{why}</div>}
            </>
          )
        }
      >
        {!view.problem && (
          <button type="button" className="primary" disabled={why !== null} onClick={onTurnOn}>
            Turn on…
          </button>
        )}
      </StateHead>
      {view.encrypted > 0 && (
        <Notice kind="warn">
          {count(view.encrypted, 'document')} {view.encrypted === 1 ? 'is' : 'are'} encrypted, but the encryption settings are missing.
          Restore encryption.yaml from a backup before you turn encryption on again, because a new key can’t open them.
        </Notice>
      )}
    </>
  )
}

function On({ view, reload, notices }: { view: EncryptionView; reload: () => void; notices: ReactNode }) {
  const [adding, setAdding] = useState<UnlockPasskey | null>(null)
  const [plan, setPlan] = useState<{ kind: 'settle' | 'decrypt'; plan: PlanView } | null>(null)
  const [testing, setTesting] = useState(false)
  /** The question before everything is decrypted, or before the key goes. */
  const [asking, setAsking] = useState<'decrypt' | 'off' | null>(null)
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
      setPlan({ kind, plan: await api.post<PlanView>('/api/encryption/plan', { kind }) })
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

  /** Null when encryption is off now, else what went wrong. */
  async function turnOff(): Promise<string | null> {
    try {
      await api.post('/api/encryption/off')
      lock()
      reload()
      return null
    } catch (e) {
      return failure(e)
    }
  }

  const inTrash = view.plainInTrash ?? 0
  const filedPlain = view.plain - inTrash
  const settled = view.plain === 0 && view.outside === 0
  const where = view.inTiers === 0
    ? `No document is in ${tiers} yet`
    : filedPlain === 0
      ? `All ${count(view.inTiers, 'document')} in ${tiers} ${view.inTiers === 1 ? 'is' : 'are'} encrypted`
      : `${filedPlain} of ${count(view.inTiers, 'document')} in ${tiers} ${filedPlain === 1 ? 'is' : 'are'} not encrypted yet`

  return (
    <FormPage
      header={
        <PageHeader title="Encryption" docs={GUIDE.encryption}>
          <Menu title="More for encryption" className="ghost icon-only" label={<Icon name="more" size={20} />}>
            <button
              type="button"
              className="menu-item"
              onClick={() =>
                void act(async () => {
                  await navigator.clipboard.writeText(view.recipient ?? '')
                  return 'The public key is copied.'
                })
              }
            >
              Copy the public key
            </button>
            <button
              type="button"
              className="menu-item danger"
              disabled={busy || plan !== null}
              onClick={() => setAsking(view.encrypted > 0 ? 'decrypt' : 'off')}
            >
              {view.encrypted > 0 ? 'Decrypt all and turn off…' : 'Turn encryption off…'}
            </button>
          </Menu>
        </PageHeader>
      }
    >
      {notices}
      {notice && <Notice kind="ok" onClose={() => setNotice(null)}>{notice}</Notice>}
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      {asking === 'decrypt' && (
        <ConfirmDialog
          title={`Decrypt ${count(view.encrypted, 'document')}?`}
          confirm="Make the plan"
          danger
          onConfirm={async () => {
            await propose('decrypt')
            return null
          }}
          onClose={() => setAsking(null)}
        >
          <p>
            These are all encrypted documents, those in the trash too. You review the plan first. When it is applied, chiro asks whether to
            turn encryption off.
          </p>
        </ConfirmDialog>
      )}
      {asking === 'off' && (
        <ConfirmDialog title="Turn encryption off?" confirm="Turn it off" danger onConfirm={turnOff} onClose={() => setAsking(null)}>
          <p>Keep your recovery key if you have backups with encrypted documents. If you turn encryption on again, you get a new one.</p>
        </ConfirmDialog>
      )}
      <StateHead
        icon="lock"
        kind={settled ? 'ok' : 'warn'}
        title="Encryption is on"
        line={
          view.tiers.length === 0 ? (
            <>
              No tier is set to be encrypted. Choose one under <Link to="/policies">Policies</Link>.
            </>
          ) : (
            <>
              {where}
              {inTrash > 0 && (
                <div>
                  {count(inTrash, 'document')} of {tiers} in the trash {inTrash === 1 ? 'is' : 'are'} not encrypted
                </div>
              )}
              {view.outside > 0 && (
                <div>
                  {count(view.outside, 'encrypted document')} {view.outside === 1 ? 'is' : 'are'} in a tier that is not encrypted
                </div>
              )}
            </>
          )
        }
      >
        {!settled && !plan && (
          <button type="button" className="primary" disabled={busy} onClick={() => void propose('settle')}>
            {view.outside === 0 ? 'Encrypt them…' : 'Fix this…'}
          </button>
        )}
      </StateHead>
      {plan && (
        <PlanCard
          plan={plan.plan}
          onDone={(outcome, said) => {
            if (plan.kind === 'decrypt' && outcome === 'applied') setAsking('off')
            setPlan(null)
            setNotice(outcome === 'applied' ? (said ?? 'Applied.') : 'Plan rejected; nothing changed.')
            reload()
          }}
        />
      )}

      <section className="panel">
        <h2>What opens them</h2>
        {none && (
          <Notice kind="warn">
            No passkey can open them at the moment. Choose “Allow…” and enter the recovery key.
          </Notice>
        )}
        {passkeyNotice && <Notice kind="ok" onClose={() => setPasskeyNotice(null)}>{passkeyNotice}</Notice>}
        <ul className="fold-list">
          {view.passkeys.map((p) => (
            <FoldRow
              key={p.credential}
              icon="passkeys"
              name={p.name}
              main={
                <>
                  <strong>{p.name}</strong>
                  <div className="muted">
                    {p.current ? 'Passkey of this browser' : 'Passkey'}
                    {!p.unlocks && ', can’t open them yet'}
                  </div>
                </>
              }
              action={
                p.unlocks ? (
                  <ConfirmButton
                    label="Stop"
                    title={`Stop ${p.name} from opening them?`}
                    confirm="Stop it"
                    className="ghost"
                    onConfirm={() => stop(p)}
                  >
                    <p>You can still sign in with it.</p>
                    <p>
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
                    Allow…
                  </button>
                )
              }
            />
          ))}
          {view.wraps
            .filter((w) => !w.here)
            .map((w) => (
              <FoldRow
                key={`${w.rp}:${w.credential}`}
                icon="passkeys"
                name={w.name}
                main={
                  <>
                    <strong>{w.name}</strong>
                    <div className="muted">
                      Passkey for {w.rp}, added {formatDate(w.added)}, doesn’t work at this address
                    </div>
                  </>
                }
                action={
                  <ConfirmButton label="Remove" title={`Remove ${w.name}?`} confirm="Remove it" className="ghost" onConfirm={() => stop(w)}>
                    <p>This passkey can no longer open them at {w.rp}.</p>
                  </ConfirmButton>
                }
              />
            ))}
          <FoldRow
            icon="note"
            name="the recovery key"
            main={
              <>
                <strong>Recovery key</strong>
                <div className="muted">Only you have it, chiro keeps no copy</div>
              </>
            }
            action={
              !testing && (
                <button type="button" className="ghost" onClick={() => setTesting(true)}>
                  Test…
                </button>
              )
            }
            notice={testing && <TestRecoveryKey view={view} onClose={() => setTesting(false)} />}
          />
        </ul>
        {adding && (
          <UnlockDialog
            title={`Let ${adding.name} open them?`}
            confirm={`Continue with ${adding.name}`}
            view={view}
            onKey={(identity) => letUnlock(adding, identity)}
            onClose={() => setAdding(null)}
            then={<p>Unlocked. Now confirm with the passkey “{adding.name}”.</p>}
          >
            <p>First unlock with {none ? 'the recovery key' : 'a passkey that already can, or with the recovery key'}. Then confirm with “{adding.name}”.</p>
          </UnlockDialog>
        )}
      </section>
    </FormPage>
  )
}

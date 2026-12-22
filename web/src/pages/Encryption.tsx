import { useState } from 'react'
import { api } from '../api.ts'
import { failure, tierWords } from '../encryption.ts'
import { Costs, Threats } from '../encryptionsetup.tsx'
import { count, formatDate } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { PlanCard } from '../planview.tsx'
import type { EncryptionView, PlanView, UnlockPasskey, WrapView } from '../types.ts'
import { ActionBar, ConfirmButton, Copy, ErrorBox, FormPage, Link, Loading, Notice, PageHeader } from '../ui.tsx'
import { UNLOCK_MINUTES, heldKey, lock, useUnlocked } from '../unlock.ts'
import { Unlock } from '../unlockview.tsx'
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
          description="Documents as age files the server itself cannot open. Which tiers are encrypted is set under Policies."
        />
      }
    >
      {v.problem && (
        <Notice kind="error">
          {v.problem} The recovery key still opens every encrypted file. A file that changed on its own was changed by something that can write
          the vault folder: see <Link to="/doctor">Doctor</Link> for what to do.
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
        Every document lies on the server’s disk as it is. Turned on, the {count(view.inTiers, 'document')} in {tiers} can become{' '}
        <a href="https://age-encryption.org" target="_blank" rel="noopener noreferrer">
          age
        </a>{' '}
        files. The server keeps only the public key: it can encrypt a document and never open one again. You open them in this browser, with a
        touch of your passkey or with a recovery key that is shown once.
      </p>
      <h3>What it costs</h3>
      <Costs tier={tiers} />
      <Threats />
      {view.encrypted > 0 && (
        <Notice kind="warn">
          {count(view.encrypted, 'document')} of this vault {view.encrypted === 1 ? 'is' : 'are'} encrypted, and its encryption settings are gone.
          Bring encryption.yaml back from a backup before you turn encryption on again: a new key does not open them.
        </Notice>
      )}
      <p>
        You choose the tiers and turn encryption on under <Link to="/policies">Policies</Link>.
      </p>
    </section>
  )
}

function On({ view, reload }: { view: EncryptionView; reload: () => void }) {
  const unlocked = useUnlocked(view.recipient)
  const [plan, setPlan] = useState<PlanView | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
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

  const letUnlock = (p: UnlockPasskey) =>
    act(async () => {
      const identity = heldKey(view.recipient)
      if (!identity) throw new Error('Unlock this tab first: the key is wrapped for the passkey here.')
      // One touch does both: chiro checks it, so that a session alone lets no passkey in, and it gives the secret.
      const start = await api.post<{ ceremony: string; publicKey: Record<string, unknown> }>('/api/encryption/passkeys/options', {})
      const touch = await getPasskeyWithSecret(
        { ...start.publicKey, allowCredentials: [{ type: 'public-key', id: p.credential }] },
        fromB64url(view.prfSalt!),
      )
      if (!touch.secret) {
        throw new Error(`“${p.name}” gave no key: its authenticator or this browser lacks the PRF extension. It still signs you in.`)
      }
      const wrapped = await wrap(identity, touch.secret, view.prfSalt!, view.recipient!, touch.credential.id as string)
      await api.post('/api/encryption/passkeys', { ceremony: start.ceremony, credential: touch.credential, ...wrapped })
      return `“${p.name}” can unlock now.`
    })

  const stop = (w: Pick<WrapView, 'credential' | 'name'>) =>
    act(async () => {
      await api.del(`/api/encryption/passkeys/${w.credential}`)
      return `“${w.name}” can no longer unlock.`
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
            ` ${count(inTrash, 'document')} of ${tiers} in the trash ${inTrash === 1 ? 'is' : 'are'} not encrypted: trashed from there, or the earlier file of a document there (the scan OCR replaced).`}
          {view.outside > 0 &&
            ` ${count(view.outside, 'encrypted document')} ${view.outside === 1 ? 'is' : 'are'} in a tier that is not encrypted. AI clients see nothing of ${view.outside === 1 ? 'it' : 'them'} until decrypted.`}
        </p>
        <p>
          A document filed into {tiers} is encrypted with the filing: the plan that moves it there says so. One taken out is decrypted by its plan,
          in this browser, with your key. The tiers are set under <Link to="/policies">Policies</Link>.
        </p>
        {(view.plain > 0 || view.outside > 0) && !plan && (
          <ActionBar>
            <button type="button" className="primary" disabled={busy} onClick={() => void propose('settle')}>
              {view.outside === 0 ? 'Encrypt them…' : 'Settle…'}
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
        <h2>This tab</h2>
        {unlocked ? (
          <>
            <p>
              <Icon name="tierOpen" size={16} /> Unlocked. The key is in this tab’s memory until {UNLOCK_MINUTES} minutes after its last use, a
              reload, or:
            </p>
            <button type="button" onClick={lock}>
              <Icon name="tierSealed" size={16} />
              Lock
            </button>
          </>
        ) : (
          <>
            <p>Locked. Unlock here to try your passkey or your recovery key, or to let another passkey unlock.</p>
            <Unlock view={view} onKey={() => setNotice('That key opens this vault’s documents.')} />
          </>
        )}
      </section>

      <section className="panel">
        <h2>Passkeys that unlock</h2>
        {none && (
          <Notice kind="warn">
            No passkey of this server can unlock here: only the recovery key opens the documents. Unlock with it above, then let a passkey unlock.
          </Notice>
        )}
        <table className="list compact phone-cards">
          <tbody>
            {view.passkeys.map((p) => (
              <tr key={p.credential}>
                <td>
                  {p.name} {p.current && <span className="flag">used for this sign-in</span>}
                </td>
                <td>{p.unlocks ? 'can unlock' : 'cannot unlock yet'}</td>
                <td className="actions">
                  {p.unlocks ? (
                    <ConfirmButton
                      label="Stop unlocking"
                      title={`Stop ${p.name} from unlocking?`}
                      confirm="Stop it"
                      className="ghost"
                      onConfirm={() => stop(p)}
                    >
                      <p>It still signs you in. To unlock with it again, unlock with another passkey or the recovery key and add it here.</p>
                      <p>
                        This removes chiro’s copy of the key that was wrapped for it; the vault’s key stays the same. Whoever has this passkey and
                        an older copy of the vault (a backup, a mirror’s folder) can still unwrap the key from that copy.
                      </p>
                    </ConfirmButton>
                  ) : (
                    <button
                      type="button"
                      disabled={busy || !unlocked || !view.rpId}
                      title={unlocked ? undefined : 'Unlock this tab first'}
                      onClick={() => void letUnlock(p)}
                    >
                      Let this passkey unlock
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
                    a passkey of {w.rp}, added {formatDate(w.added)}: it does not work at this address
                  </td>
                  <td className="actions">
                    <ConfirmButton label="Remove" title={`Remove ${w.name}?`} confirm="Remove it" className="ghost" onConfirm={() => stop(w)}>
                      <p>If chiro is reached at {w.rp} again, this passkey no longer unlocks there.</p>
                    </ConfirmButton>
                  </td>
                </tr>
              ))}
          </tbody>
        </table>
        <p className="muted">
          A passkey that syncs (iCloud Keychain, Google Password Manager) unlocks on every device it syncs to. One removed on the{' '}
          <Link to="/passkeys">Passkeys</Link> page can no longer unlock here. A passkey belongs to chiro’s address: on a server with another host
          name, unlock with the recovery key and let a passkey of that server unlock.
        </p>
        <p className="muted">
          Stopping or removing a passkey does not change the vault’s key. If a device or security key that could unlock is lost or stolen, stop it
          here, and to be rid of what it could still open from an old backup, decrypt everything, turn encryption off here and on again under Policies: that makes a
          new key and a new recovery key.
        </p>
      </section>

      <section className="panel">
        <h2>Recovery key</h2>
        <p>
          The 24 words, or the line that starts with AGE-SECRET-KEY-1, that were shown when encryption was turned on. chiro has no copy and cannot
          show it again. It opens every encrypted document without chiro (<code>age -d -i chiro-recovery-key.txt file.pdf.age</code>), and it
          unlocks here when no passkey does. To get a new one, turn encryption off here and on again under Policies.
        </p>
        <Threats />
      </section>

      <section className="panel">
        <h2>Turn off</h2>
        {view.encrypted > 0 ? (
          <>
            <p>
              {count(view.encrypted, 'document')} {view.encrypted === 1 ? 'is' : 'are'} encrypted, the trash included. Decrypt them first, with
              your key: a plan you review, after which the files are plain on the server again.
            </p>
            {!plan && (
              <button type="button" disabled={busy} onClick={() => void propose('decrypt')}>
                Decrypt all {view.encrypted}…
              </button>
            )}
          </>
        ) : (
          <>
            <p>Nothing is encrypted. Turning it off forgets the public key and the wrapped keys; turning it on again, under Policies, makes a new key.</p>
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
              <p>Documents filed into {tiers} are plain on the server from then on. Your recovery key no longer belongs to anything.</p>
            </ConfirmButton>
          </>
        )}
      </section>
    </>
  )
}

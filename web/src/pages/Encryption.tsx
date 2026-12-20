import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { api, message } from '../api.ts'
import { count, formatDate } from '../format.ts'
import { useBlobLink, useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { PlanCard } from '../planview.tsx'
import type { EncryptionView, PlanView, UnlockPasskey, WrapView } from '../types.ts'
import { ActionBar, ConfirmButton, Copy, ErrorBox, FormPage, Link, Loading, Notice, PageHeader, Wizard } from '../ui.tsx'
import { UNLOCK_MINUTES, heldKey, keep, lock, useUnlocked } from '../unlock.ts'
import { Unlock } from '../unlockview.tsx'
import { askedWords, decrypt, fromB64url, keyFile, newIdentity, recipientOf, toB64url, wordsOf, wrap } from '../vaultkey.ts'
import { getPasskeyWithSecret, passkeyError, passkeySecret, passkeysAvailable } from '../webauthn.ts'

type SetupOptions = { setup: string; publicKey: Record<string, unknown>; probe: string }

function failure(e: unknown): string {
  return e instanceof DOMException ? passkeyError(e) : message(e)
}

/** Encryption of the last tier: off by default, turned on with a recovery key that was proved saved. */
export default function Encryption() {
  const view = useLoad(() => api.get<EncryptionView>('/api/encryption'), [])
  const [turningOn, setTurningOn] = useState(false)
  /** What the setup said when it ended: shown above the page. */
  const [turnedOn, setTurnedOn] = useState<string | null>(null)

  if (view.error && !view.data) return <ErrorBox error={view.error} onRetry={view.reload} />
  if (!view.data) return <Loading />
  const v = view.data

  if (turningOn) {
    return (
      <Setup
        view={v}
        onCancel={() => setTurningOn(false)}
        onDone={(said) => {
          setTurningOn(false)
          setTurnedOn(said)
          view.reload()
        }}
      />
    )
  }
  return (
    <FormPage
      header={
        <PageHeader
          title="Encryption"
          description={`Documents in ${v.tier.name}, the tier that never leaves the server, as age files the server itself cannot open.`}
        />
      }
    >
      {v.problem && (
        <Notice kind="error">
          {v.problem} The recovery key still opens every encrypted file. A file that changed on its own was changed by something that can write
          the vault folder: see <Link to="/doctor">Doctor</Link> for what to do.
        </Notice>
      )}
      {turnedOn && <Notice kind="ok">{turnedOn}</Notice>}
      {v.enabled ? <On view={v} reload={view.reload} /> : <Off view={v} onTurnOn={() => setTurningOn(true)} />}
    </FormPage>
  )
}

/** What the owner gives up, said before the switch. */
function Costs({ tier }: { tier: string }) {
  return (
    <ul className="costs">
      <li>
        <strong>chiro can no longer read these documents.</strong> They are found by title, sender, date, tags and folder, not by their text. No
        OCR, no thumbnails, no check for hidden text, no AI client and no chat, ever.
      </li>
      <li>
        <strong>Names stay readable.</strong> File names, folders and each document’s notes file (title, date, sender, tags and your own notes on
        it) are not encrypted: chiro lists and finds documents by them. Nothing secret belongs in the title or the notes of a document in {tier}.
      </li>
      <li>
        <strong>Without a passkey that can unlock and without the recovery key, the documents are gone.</strong> Nobody can bring them back: not
        chiro, not the server’s admin, not a backup.
      </li>
      <li>
        <strong>It protects files at rest, not a server someone else controls while it runs.</strong>
      </li>
    </ul>
  )
}

function Threats() {
  return (
    <details>
      <summary>What it protects against, and what not</summary>
      <p>It protects a document from the moment it is encrypted against:</p>
      <ul>
        <li>a copy of the disk or of a provider’s snapshot;</li>
        <li>a backup, at any target, even with the backup’s password;</li>
        <li>a leak of the vault folder;</li>
        <li>a host’s admin who looks into files.</li>
      </ul>
      <p>It does not protect:</p>
      <ul>
        <li>
          against someone who controls the running server. The server hands this browser the code that decrypts; whoever can change that code can
          make it send the key or a document elsewhere. And a document that comes in through the server (an upload, a share) is plain on it until it
          is filed;
        </li>
        <li>
          what was there before: a document that was plain on this disk left traces (the file system, the trash, earlier backups) that encrypting
          it does not wipe;
        </li>
        <li>names: file names, folders, titles, senders, dates, tags, notes;</li>
        <li>
          against changes: whoever can write the vault can replace an encrypted file with another. Encryption keeps documents secret; it does not
          prove they are untouched;
        </li>
        <li>a stolen, unlocked device with a signed-in browser and a passkey that unlocks.</li>
      </ul>
    </details>
  )
}

function Off({ view, onTurnOn }: { view: EncryptionView; onTurnOn: () => void }) {
  const unavailable = !view.rpId ? 'Passkeys need chiro’s https address (CHIRO_PUBLIC_URL): encryption is turned on with one.' : passkeysAvailable()
  return (
    <>
      <section className="panel">
        <h2>Off</h2>
        <p>
          The {count(view.inTier, 'document')} in {view.tier.name} lie on the server’s disk as every other file does. Turned on, each of them
          becomes an <a href="https://age-encryption.org" target="_blank" rel="noopener noreferrer">age</a> file. The server keeps only the public
          key: it can encrypt a document and never open one again. You open them in this browser, with a touch of your passkey or with a recovery
          key that is shown once.
        </p>
        <h3>What it costs</h3>
        <Costs tier={view.tier.name} />
        <Threats />
        {view.encrypted > 0 && (
          <Notice kind="warn">
            {count(view.encrypted, 'document')} of this vault {view.encrypted === 1 ? 'is' : 'are'} encrypted, and its encryption settings are
            gone. Bring encryption.yaml back from a backup before you turn encryption on again: a new key does not open them.
          </Notice>
        )}
        {unavailable && <Notice kind="warn">{unavailable}</Notice>}
        <ActionBar>
          <button type="button" className="primary" disabled={!!unavailable} onClick={onTurnOn}>
            Turn on…
          </button>
        </ActionBar>
      </section>
    </>
  )
}

const STEPS = ['What it does', 'Recovery key', 'Check', 'Turn on']

/** How many of the 24 words the check asks for. */
const ASKED = 3

function Setup({ view, onCancel, onDone }: { view: EncryptionView; onCancel: () => void; onDone: (said: string) => void }) {
  const [step, setStep] = useState(0)
  /** What this browser's passkey answered when asked for a key; null until asked. */
  const [canUnlock, setCanUnlock] = useState<boolean | null>(null)
  // Made here and kept in this component's memory only: leaving the setup forgets it.
  const [identity] = useState(newIdentity)
  const [recipient, setRecipient] = useState<string | null>(null)
  const [asked, setAsked] = useState<number[]>([])
  const [answers, setAnswers] = useState<Record<number, string>>({})
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [today] = useState(() => new Date().toISOString().slice(0, 10))

  useEffect(() => {
    void recipientOf(identity).then(setRecipient)
  }, [identity])

  function go(to: number) {
    setError(null)
    if (to === 2) {
      // Other words on every try.
      setAsked(askedWords(ASKED))
      setAnswers({})
    }
    setStep(to)
  }

  async function probe() {
    setBusy(true)
    setError(null)
    try {
      const answer = await passkeySecret(
        view.rpId!,
        view.passkeys.map((p) => p.credential),
        crypto.getRandomValues(new Uint8Array(32)),
      )
      setCanUnlock(answer.secret !== null)
    } catch (e) {
      setError(failure(e))
    } finally {
      setBusy(false)
    }
  }

  function check() {
    const words = wordsOf(identity)
    const wrong = asked.filter((n) => (answers[n] ?? '').trim().toLowerCase() !== words[n - 1])
    if (wrong.length === 0) return go(3)
    setError(
      `${wrong.length === 1 ? `Word ${wrong[0]} does` : `Words ${wrong.join(', ').replace(/, ([^,]*)$/, ' and $1')} do`} not match. Look at your copy; Back shows the key again.`,
    )
  }

  async function turnOn() {
    if (!recipient) return
    setBusy(true)
    setError(null)
    try {
      const start = await api.post<SetupOptions>('/api/encryption/setup', { recipient })
      const salt = crypto.getRandomValues(new Uint8Array(32))
      const prfSalt = toB64url(salt)
      const touch = await getPasskeyWithSecret(start.publicKey, salt)
      // The key made here opens what this server encrypts to it: proved before anything is encrypted.
      const opened = await decrypt(fromB64url(start.probe), identity)
      const credential = touch.credential.id as string
      const wrapped = touch.secret ? await wrap(identity, touch.secret, prfSalt, recipient, credential) : null
      await api.post<EncryptionView>(`/api/encryption/setup/${start.setup}`, {
        credential: touch.credential,
        probe: toB64url(opened),
        prfSalt,
        wrap: wrapped,
      })
      keep(identity, recipient)
      onDone(
        wrapped
          ? 'Encryption is on, and the passkey you touched can unlock. Nothing is encrypted yet.'
          : 'Encryption is on. The passkey you touched gave no key: only the recovery key unlocks until a passkey that can is added. Nothing is encrypted yet.',
      )
    } catch (e) {
      setError(failure(e))
      setBusy(false)
    }
  }

  let body: ReactNode
  let actions: ReactNode
  if (step === 0) {
    body = (
      <>
        <p>
          Every document in {view.tier.name} becomes an age file on the server’s disk. The server keeps the public key only. This browser makes the
          key, shows it to you once as a recovery key, and wraps it for your passkey, so that a touch unlocks it here.
        </p>
        <h3>What it costs</h3>
        <Costs tier={view.tier.name} />
        <Threats />
        <h3>Your passkey</h3>
        <p>A passkey unlocks when it can give this browser a key of its own (the PRF extension). Ask the one you are signed in with:</p>
        {canUnlock === true && <Notice kind="ok">This passkey can unlock.</Notice>}
        {canUnlock === false && (
          <Notice kind="warn">
            This passkey cannot unlock: it gave no key. You can still turn encryption on and unlock with the recovery key each time, or add a
            passkey that can later.
          </Notice>
        )}
        <button type="button" disabled={busy} onClick={() => void probe()}>
          <Icon name="passkeys" size={16} />
          {canUnlock === null ? 'Ask my passkey' : 'Ask again'}
        </button>
      </>
    )
    actions = (
      <ActionBar sticky start={<button type="button" onClick={onCancel}>Cancel</button>}>
        <button type="button" className="primary" disabled={canUnlock === null || !recipient} onClick={() => go(1)}>
          Next
        </button>
      </ActionBar>
    )
  } else if (step === 1) {
    body = recipient && (
      <>
        <Notice kind="warn">
          This is shown once. chiro does not keep it and cannot show it again. Whoever has it reads every encrypted document; without it and without
          a passkey that can unlock, they are lost.
        </Notice>
        <RecoverySheet identity={identity} recipient={recipient} date={today} />
        <p className="muted">Keep it off the server: printed, or in a password manager. The next step asks for three of the words.</p>
      </>
    )
    actions = (
      <ActionBar sticky start={<button type="button" onClick={() => go(0)}>Back</button>}>
        <button type="button" className="primary" onClick={() => go(2)}>
          I have saved it
        </button>
      </ActionBar>
    )
  } else if (step === 2) {
    body = (
      <form
        id="recovery-check"
        onSubmit={(e) => {
          e.preventDefault()
          check()
        }}
      >
        <p>From your copy of the recovery key, enter these {ASKED} words.</p>
        <div className="word-check">
          {asked.map((n, i) => (
            <label key={n}>
              Word {n}
              <input
                value={answers[n] ?? ''}
                onChange={(e) => setAnswers({ ...answers, [n]: e.target.value })}
                autoFocus={i === 0}
                autoComplete="off"
                autoCapitalize="off"
                autoCorrect="off"
                spellCheck={false}
                required
              />
            </label>
          ))}
        </div>
      </form>
    )
    actions = (
      <ActionBar sticky start={<button type="button" onClick={() => go(1)}>Back</button>}>
        <button type="submit" form="recovery-check" className="primary">
          Check
        </button>
      </ActionBar>
    )
  } else {
    body = (
      <>
        <p>
          The words match. A touch of your passkey now turns encryption on: the server checks it as it checks a sign-in, and this browser proves
          that its key opens what the server encrypts.
        </p>
        <p>
          Nothing is encrypted by this step. Afterwards the page offers one plan that encrypts the {count(view.inTier, 'document')} in{' '}
          {view.tier.name}, for you to review and apply.
        </p>
        {canUnlock === false && (
          <Notice kind="warn">The passkey you asked cannot unlock: with it, only the recovery key opens your documents.</Notice>
        )}
      </>
    )
    actions = (
      <ActionBar sticky start={<button type="button" disabled={busy} onClick={() => go(2)}>Back</button>}>
        <button type="button" className="primary" disabled={busy} onClick={() => void turnOn()}>
          <Icon name="passkeys" size={16} />
          Turn on with my passkey
        </button>
      </ActionBar>
    )
  }

  return (
    <Wizard title="Turn on encryption" onClose={onCancel} steps={STEPS} current={step} actions={actions}>
      {body}
      {error && <ErrorBox error={error} />}
    </Wizard>
  )
}

/** The recovery key as the owner keeps it: the words, numbered, and the line the age tool reads. */
function RecoverySheet({ identity, recipient, date }: { identity: string; recipient: string; date: string }) {
  const download = useRef<HTMLAnchorElement>(null)
  const file = useMemo(() => keyFile(identity, recipient, date), [identity, recipient, date])
  useBlobLink(download, file, 'text/plain')
  return (
    <>
      <section className="panel recovery-sheet" aria-label="Recovery key">
        <h2>chiro recovery key</h2>
        <p className="muted">
          Made {formatDate(date)} · public key <code>{recipient}</code>
        </p>
        <ol className="recovery-words">
          {wordsOf(identity).map((word, i) => (
            <li key={i}>{word}</li>
          ))}
        </ol>
        <p className="muted">The same key for the age tool (age -d -i chiro-recovery-key.txt file.pdf.age):</p>
        <p>
          <code className="recovery-line">{identity}</code>
        </p>
      </section>
      <div className="recovery-actions">
        <a ref={download} className="button" download="chiro-recovery-key.txt">
          <Icon name="download" size={16} />
          Download
        </a>
        <button type="button" onClick={() => window.print()}>
          Print
        </button>
      </div>
    </>
  )
}

function On({ view, reload }: { view: EncryptionView; reload: () => void }) {
  const unlocked = useUnlocked(view.recipient)
  const [plan, setPlan] = useState<PlanView | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const tier = view.tier.name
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
          {view.inTier === 0
            ? `No document is in ${tier} yet.`
            : filedPlain === 0
              ? `All ${count(view.inTier, 'document')} in ${tier} ${view.inTier === 1 ? 'is' : 'are'} encrypted.`
              : `${filedPlain} of ${count(view.inTier, 'document')} in ${tier} ${filedPlain === 1 ? 'is' : 'are'} not encrypted yet.`}
          {inTrash > 0 &&
            ` ${count(inTrash, 'document')} of ${tier} in the trash ${inTrash === 1 ? 'is' : 'are'} not encrypted: trashed from there, or the earlier file of a document there (the scan OCR replaced).`}
          {view.outside > 0 &&
            ` ${count(view.outside, 'encrypted document')} ${view.outside === 1 ? 'is' : 'are'} no longer in ${tier} by folder, rule or own tier, and ${view.outside === 1 ? 'stays' : 'stay'} there while encrypted.`}
        </p>
        <p>
          A document filed into {tier} is encrypted with the filing: the plan that moves it there says so. One taken out is decrypted by its plan,
          in this browser, with your key.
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
          here, and to be rid of what it could still open from an old backup, decrypt everything, turn encryption off and on again: that makes a
          new key and a new recovery key.
        </p>
      </section>

      <section className="panel">
        <h2>Recovery key</h2>
        <p>
          The 24 words, or the line that starts with AGE-SECRET-KEY-1, that were shown when encryption was turned on. chiro has no copy and cannot
          show it again. It opens every encrypted document without chiro (<code>age -d -i chiro-recovery-key.txt file.pdf.age</code>), and it
          unlocks here when no passkey does. To get a new one, turn encryption off and on again.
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
            <p>Nothing is encrypted. Turning it off forgets the public key and the wrapped keys; turning it on again makes a new key.</p>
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
              <p>Documents filed into {tier} are plain on the server from then on. Your recovery key no longer belongs to anything.</p>
            </ConfirmButton>
          </>
        )}
      </section>
    </>
  )
}

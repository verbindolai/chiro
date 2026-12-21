// Turning encryption on: what it costs, the recovery key, the check that it was saved, and the
// passkey's touch. Opened from the tiers on the Policies page, where a tier allows encryption.
import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { api } from './api.ts'
import { failure, tierWords } from './encryption.ts'
import { count, formatDate } from './format.ts'
import { useBlobLink } from './hooks.ts'
import { Icon } from './icons.tsx'
import type { EncryptionView } from './types.ts'
import { ActionBar, ErrorBox, Notice, Wizard } from './ui.tsx'
import { keep } from './unlock.ts'
import { askedWords, decrypt, fromB64url, keyFile, newIdentity, recipientOf, toB64url, wordsOf, wrap } from './vaultkey.ts'
import { getPasskeyWithSecret, passkeySecret } from './webauthn.ts'

type SetupOptions = { setup: string; publicKey: Record<string, unknown>; probe: string }

/** What the owner gives up, said before the switch. */
export function Costs({ tier }: { tier: string }) {
  return (
    <ul className="costs">
      <li>
        <strong>chiro can no longer read these documents.</strong> They are found by title, sender, date, tags and folder, not by their text. No
        OCR, no thumbnails, no check for hidden text. No AI client and no chat sees them, not even their titles.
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

export function Threats() {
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

const STEPS = ['What it does', 'Recovery key', 'Check', 'Turn on']

/** How many of the 24 words the check asks for. */
const ASKED = 3

export function EncryptionSetup({ view, onCancel, onDone }: { view: EncryptionView; onCancel: () => void; onDone: (said: string) => void }) {
  const tiers = tierWords(view.tiers)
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
          Every document in {tiers} becomes an age file on the server’s disk. The server keeps the public key only. This browser makes the
          key, shows it to you once as a recovery key, and wraps it for your passkey, so that a touch unlocks it here.
        </p>
        <h3>What it costs</h3>
        <Costs tier={tiers} />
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
          Nothing is encrypted by this step. Afterwards the Encryption page offers one plan that encrypts the {count(view.inTiers, 'document')} in{' '}
          {tiers}, for you to review and apply.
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

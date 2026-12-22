// Turning encryption on: what it costs, the recovery key, the check that it was saved, and the
// passkey's touch. Opened from the tiers on the Policies page, where a tier allows encryption.
import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { api } from './api.ts'
import { GUIDE } from './docs.ts'
import { failure, tierWords } from './encryption.ts'
import { count, formatDate } from './format.ts'
import { useBlobLink } from './hooks.ts'
import { Icon } from './icons.tsx'
import type { EncryptionView } from './types.ts'
import { ActionBar, DocsLink, ErrorBox, Notice, Wizard } from './ui.tsx'
import { keep } from './unlock.ts'
import { askedWords, decrypt, fromB64url, keyFile, newIdentity, recipientOf, toB64url, wordsOf, wrap } from './vaultkey.ts'
import { getPasskeyWithSecret, passkeySecret } from './webauthn.ts'

type SetupOptions = { setup: string; publicKey: Record<string, unknown>; probe: string }

/** What the owner gives up, said before the switch. */
function Costs() {
  return (
    <ul className="costs">
      <li>
        <strong>You can lose documents.</strong> If you lose the recovery key and every passkey that can unlock, nobody can open them again. A
        backup doesn’t help.
      </li>
      <li>
        <strong>chiro can’t read these documents anymore.</strong> You find them by title, sender, date, tags and folder, but not by their
        text. AI clients can’t see them at all.
      </li>
      <li>
        <strong>Names and notes are not encrypted.</strong> Don’t write anything secret in a title or a note.
      </li>
      <li>
        <strong>It doesn’t protect against someone who controls the server.</strong> <DocsLink to={GUIDE.encryptionLimits} />
      </li>
    </ul>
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
      `${wrong.length === 1 ? `Word ${wrong[0]} does` : `Words ${wrong.join(', ').replace(/, ([^,]*)$/, ' and $1')} do`} not match. Check your copy, or go back to see the key again.`,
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
          ? 'Encryption is on, and your passkey can unlock documents. No document is encrypted yet.'
          : 'Encryption is on. Your passkey can’t unlock documents, so you need the recovery key for this. No document is encrypted yet.',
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
          Documents in {tiers} are stored encrypted on the server. Only you can open them, with a passkey or with a recovery key
          that you save in the next step.
        </p>
        <h3>Before you turn it on</h3>
        <Costs />
        <h3>Your passkey</h3>
        <p>Not every passkey can unlock documents. Check yours before you continue.</p>
        {canUnlock === true && <Notice kind="ok">This passkey can unlock documents.</Notice>}
        {canUnlock === false && (
          <Notice kind="warn">
            This passkey can’t unlock documents. You can still turn encryption on and use the recovery key, or add another passkey
            later.
          </Notice>
        )}
        <button type="button" disabled={busy} onClick={() => void probe()}>
          <Icon name="passkeys" size={16} />
          {canUnlock === null ? 'Check my passkey' : 'Check again'}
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
          The recovery key is only shown now, and chiro doesn’t keep a copy. Anyone who has it can read your encrypted
          documents.
        </Notice>
        <RecoverySheet identity={identity} recipient={recipient} date={today} />
        <p className="muted">Print it or save it in a password manager, but not on this server. In the next step you enter three of the words.</p>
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
        <p>Enter these {ASKED} words from your copy of the recovery key.</p>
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
          The words are correct. Confirm with your passkey to turn encryption on.
        </p>
        <p>
          This doesn’t encrypt any documents yet.
          {view.inTiers > 0 &&
            ` Afterwards, you can encrypt the ${count(view.inTiers, 'document')} in ${tiers} on the Encryption page.`}
        </p>
        {canUnlock === false && (
          <Notice kind="warn">Your passkey can’t unlock documents. You can only open them with the recovery key.</Notice>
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

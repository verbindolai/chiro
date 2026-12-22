import { useEffect, useId, useRef, useState, type ReactNode } from 'react'
import { message } from './api.ts'
import { useInView } from './hooks.ts'
import { Icon } from './icons.tsx'
import type { EncryptionView } from './types.ts'
import { ActionBar, ErrorBox, Notice } from './ui.tsx'
import { UNLOCK_MINUTES, heldKey, keep, lock, unlockWithPasskey, unlockWithRecoveryKey, useAnyUnlocked, useUnlocked, wrapsHere } from './unlock.ts'
import { passkeyError, passkeysAvailable } from './webauthn.ts'

/**
 * The two ways to the vault's key: a touch of a passkey that can unlock, or the recovery key. The
 * key goes to [onKey] for this one use; with [offerKeep], a box keeps it in this tab for a while.
 */
export function Unlock({
  view,
  onKey,
  offerKeep = false,
  action = 'Unlock',
  disabled,
  onCancel,
}: {
  view: EncryptionView
  onKey: (identity: string) => void | Promise<void>
  /** For reading, where the next document would ask again. A single change needs the key once. */
  offerKeep?: boolean
  /** What the button says: "Unlock", "Unlock and apply". */
  action?: string
  disabled?: boolean
  /** In a dialog: its Cancel, on the left of the row. */
  onCancel?: () => void
}) {
  const [remember, setRemember] = useState(true)
  const [typing, setTyping] = useState(false)
  const [text, setText] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const withPasskey = wrapsHere(view).length > 0 && passkeysAvailable() === null
  const recovery = typing || !withPasskey
  const cancel = onCancel && (
    <button type="button" disabled={busy} onClick={onCancel}>
      Cancel
    </button>
  )

  async function run(get: () => Promise<string>) {
    setBusy(true)
    setError(null)
    try {
      const identity = await get()
      if (offerKeep && remember && view.recipient) keep(identity, view.recipient)
      setText('')
      await onKey(identity)
    } catch (e) {
      setError(e instanceof DOMException ? passkeyError(e) : message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="unlock">
      {!withPasskey && (
        <p className="muted">
          No passkey can unlock here{view.rpId ? '' : ', because passkeys need an https address'}. Use the recovery key.
        </p>
      )}
      {recovery && (
        <form
          className="unlock-key"
          onSubmit={(e) => {
            e.preventDefault()
            void run(() => unlockWithRecoveryKey(text, view))
          }}
        >
          <RecoveryKeyField value={text} onChange={setText} />
          {withPasskey && (
            <button type="button" className="link unlock-other" disabled={busy} onClick={() => setTyping(false)}>
              Use a passkey instead
            </button>
          )}
          <ActionBar start={cancel}>
            <button type="submit" className="primary" disabled={busy || disabled || !text.trim()}>
              {action}
            </button>
          </ActionBar>
        </form>
      )}
      {!recovery && (
        <>
          <button type="button" className="link unlock-other" disabled={busy} onClick={() => setTyping(true)}>
            Use the recovery key instead
          </button>
          <ActionBar start={cancel}>
            <button type="button" className="primary" disabled={busy || disabled} onClick={() => void run(() => unlockWithPasskey(view))}>
              <Icon name="passkeys" size={16} />
              {action}
            </button>
          </ActionBar>
        </>
      )}
      {offerKeep && (
        <label className="check">
          <input type="checkbox" checked={remember} onChange={(e) => setRemember(e.target.checked)} /> Keep unlocked in this tab for{' '}
          {UNLOCK_MINUTES} minutes
        </label>
      )}
      {error && <ErrorBox error={error} />}
    </div>
  )
}

/** On every page while this tab holds the vault's key: that it does, and the way to end it. */
export function UnlockedBar() {
  if (!useAnyUnlocked()) return null
  return (
    <div className="unlocked-bar">
      <span className="muted" title={`Locks ${UNLOCK_MINUTES} minutes after the last use, or when you reload.`}>
        <Icon name="tierOpen" size={16} /> Unlocked in this tab
      </span>
      <button type="button" className="small" onClick={lock}>
        <Icon name="tierSealed" size={16} />
        Lock
      </button>
    </div>
  )
}

function RecoveryKeyField({ value, onChange }: { value: string; onChange: (value: string) => void }) {
  const id = useId()
  return (
    <>
      <label htmlFor={id}>Recovery key (24 words, or the line that starts with AGE-SECRET-KEY-1)</label>
      <textarea
        id={id}
        rows={3}
        value={value}
        onChange={(e) => onChange(e.target.value)}
        autoComplete="off"
        autoCapitalize="off"
        autoCorrect="off"
        spellCheck={false}
        required
      />
    </>
  )
}

/** Tells whether the recovery key the owner saved is this vault's. It stays in this browser and unlocks nothing. */
export function TestRecoveryKey({ view }: { view: EncryptionView }) {
  const [open, setOpen] = useState(false)
  const [text, setText] = useState('')
  const [result, setResult] = useState<{ ok: boolean; text: string } | null>(null)

  async function test() {
    try {
      await unlockWithRecoveryKey(text, view)
      setText('')
      setResult({ ok: true, text: 'This recovery key works.' })
    } catch (e) {
      setResult({ ok: false, text: message(e) })
    }
  }

  if (!open) {
    return (
      <button type="button" onClick={() => setOpen(true)}>
        Test recovery key…
      </button>
    )
  }
  return (
    <form
      className="unlock-key"
      onSubmit={(e) => {
        e.preventDefault()
        void test()
      }}
    >
      <RecoveryKeyField
        value={text}
        onChange={(value) => {
          setText(value)
          setResult(null)
        }}
      />
      <ActionBar
        start={
          <button
            type="button"
            onClick={() => {
              setOpen(false)
              setText('')
              setResult(null)
            }}
          >
            Close
          </button>
        }
      >
        <button type="submit" className="primary" disabled={!text.trim()}>
          Test
        </button>
      </ActionBar>
      <div aria-live="polite">{result && (result.ok ? <Notice kind="ok">{result.text}</Notice> : <ErrorBox error={result.text} />)}</div>
    </form>
  )
}

/**
 * A change that needs the vault's key, in a modal dialog: what will happen, then the unlock, or a
 * single button when this tab is unlocked. The dialog stays while the change runs. With [then], the
 * unlock only leads to that button: for a change that asks for another passkey, so that no two
 * prompts follow each other unannounced.
 */
export function UnlockDialog({
  title,
  confirm,
  view,
  onKey,
  onClose,
  then,
  children,
}: {
  title: string
  /** The button's words when this tab is unlocked already. */
  confirm: string
  view: EncryptionView
  /** Does the change with the key: null when done, else what went wrong. */
  onKey: (identity: string) => Promise<string | null>
  onClose: () => void
  /** What the button does, shown with it in place of [children]. */
  then?: ReactNode
  children: ReactNode
}) {
  const ref = useRef<HTMLDialogElement>(null)
  useInView(ref)
  const id = useId()
  const unlocked = useUnlocked(view.recipient)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  // The key from the step before [then]: gone with the dialog.
  const [once, setOnce] = useState<string | null>(null)
  const ready = unlocked || busy || once !== null
  useEffect(() => {
    const dialog = ref.current
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null
    if (dialog && !dialog.open) dialog.showModal()
    // Not the first button of the dialog, which leads to the other way to unlock.
    dialog?.querySelector<HTMLElement>('textarea, button.primary')?.focus()
    return () => {
      if (opener?.isConnected) opener.focus()
    }
  }, [])

  async function go(identity: string) {
    setBusy(true)
    setError(null)
    const problem = await onKey(identity).catch((e: unknown) => message(e))
    if (problem) {
      setBusy(false)
      setError(problem)
    } else {
      onClose()
    }
  }

  return (
    <dialog
      ref={ref}
      className="confirm-dialog"
      aria-labelledby={id}
      onCancel={(e) => {
        if (busy) e.preventDefault()
      }}
      onClose={onClose}
      onClick={(e) => {
        if (e.target === e.currentTarget && !busy) onClose()
      }}
    >
      <div className="dialog-body">
        <h2 id={id}>{title}</h2>
        {ready && then ? then : children}
        {error && <ErrorBox error={error} />}
        {ready ? (
          <ActionBar>
            <button type="button" disabled={busy} onClick={onClose}>
              Cancel
            </button>
            <button
              type="button"
              className="primary"
              disabled={busy}
              onClick={() => {
                const identity = heldKey(view.recipient) ?? once
                if (identity) void go(identity)
              }}
            >
              {busy ? 'Working…' : confirm}
            </button>
          </ActionBar>
        ) : (
          <Unlock view={view} action={then ? 'Unlock' : confirm} onKey={then ? setOnce : go} onCancel={onClose} />
        )}
      </div>
    </dialog>
  )
}

import { useEffect, useId, useRef, useState, type ReactNode } from 'react'
import { message } from './api.ts'
import { Icon } from './icons.tsx'
import type { EncryptionView } from './types.ts'
import { ActionBar, ErrorBox } from './ui.tsx'
import { UNLOCK_MINUTES, heldKey, keep, unlockWithPasskey, unlockWithRecoveryKey, useUnlocked, wrapsHere } from './unlock.ts'
import { passkeyError, passkeysAvailable } from './webauthn.ts'

/**
 * The two ways to the vault's key: a touch of a passkey that can unlock, or the recovery key. The
 * key goes to [onKey]; it is kept in this tab only when the box says so.
 */
export function Unlock({
  view,
  onKey,
  action = 'Unlock',
  disabled,
  onCancel,
}: {
  view: EncryptionView
  onKey: (identity: string) => void | Promise<void>
  /** What the buttons say: "Unlock", "Unlock and apply". */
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
  const id = useId()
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
      if (remember && view.recipient) keep(identity, view.recipient)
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
          No passkey of this server can unlock here{view.rpId ? '' : ' (passkeys need chiro’s https address)'}: the recovery key does.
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
          <label htmlFor={id}>Recovery key: the 24 words, or the line that starts with AGE-SECRET-KEY-1</label>
          <textarea
            id={id}
            rows={3}
            value={text}
            onChange={(e) => setText(e.target.value)}
            autoComplete="off"
            autoCapitalize="off"
            autoCorrect="off"
            spellCheck={false}
            required
          />
          <ActionBar
            start={
              <>
                {cancel}
                {withPasskey && (
                  <button type="button" disabled={busy} onClick={() => setTyping(false)}>
                    Use a passkey instead
                  </button>
                )}
              </>
            }
          >
            <button type="submit" className="primary" disabled={busy || disabled || !text.trim()}>
              {action} with the recovery key
            </button>
          </ActionBar>
        </form>
      )}
      {!recovery && (
        <ActionBar
          start={
            <>
              {cancel}
              <button type="button" disabled={busy} onClick={() => setTyping(true)}>
                Use the recovery key
              </button>
            </>
          }
        >
          <button type="button" className="primary" disabled={busy || disabled} onClick={() => void run(() => unlockWithPasskey(view))}>
            <Icon name="passkeys" size={16} />
            {action} with a passkey
          </button>
        </ActionBar>
      )}
      <label className="check">
        <input type="checkbox" checked={remember} onChange={(e) => setRemember(e.target.checked)} /> Keep unlocked in this tab for {UNLOCK_MINUTES}{' '}
        minutes
      </label>
      {error && <ErrorBox error={error} />}
    </div>
  )
}

/**
 * A change that needs the vault's key, in a modal dialog: what will happen, then the unlock, or a
 * single button when this tab is unlocked. The dialog stays while the change runs.
 */
export function UnlockDialog({
  title,
  confirm,
  view,
  onKey,
  onClose,
  children,
}: {
  title: string
  /** The button's words when this tab is unlocked already. */
  confirm: string
  view: EncryptionView
  /** Does the change with the key: null when done, else what went wrong. */
  onKey: (identity: string) => Promise<string | null>
  onClose: () => void
  children: ReactNode
}) {
  const ref = useRef<HTMLDialogElement>(null)
  const id = useId()
  const unlocked = useUnlocked(view.recipient)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    const dialog = ref.current
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null
    if (dialog && !dialog.open) dialog.showModal()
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
        {children}
        {error && <ErrorBox error={error} />}
        {unlocked || busy ? (
          <ActionBar>
            <button type="button" disabled={busy} onClick={onClose}>
              Cancel
            </button>
            <button
              type="button"
              className="primary"
              disabled={busy}
              onClick={() => {
                const identity = heldKey(view.recipient)
                if (identity) void go(identity)
              }}
            >
              {busy ? 'Working…' : confirm}
            </button>
          </ActionBar>
        ) : (
          <Unlock view={view} action={confirm} onKey={go} onCancel={onClose} />
        )}
      </div>
    </dialog>
  )
}

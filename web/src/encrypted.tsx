// An encrypted document's viewer. The server sends the age file as it lies on its disk; this
// browser decrypts it with the owner's key and shows it from memory (plain.tsx).

import { useEffect, useRef, useState } from 'react'
import { api, message } from './api.ts'
import { useBlobLink, useLoad } from './hooks.ts'
import { Icon } from './icons.tsx'
import { Plain } from './plain.tsx'
import type { DocDetail, EncryptionView } from './types.ts'
import { ErrorBox, Link, Loading, Notice } from './ui.tsx'
import { isAgeFile } from './fileName.ts'
import { encryptedFile, heldKey, isUnlocked, plainName, UNLOCK_MINUTES, useUnlocked } from './unlock.ts'
import { Unlock } from './unlockview.tsx'
import { decrypt } from './vaultkey.ts'

export function EncryptedViewer({ detail, id }: { detail: DocDetail; id: string }) {
  const view = useLoad(() => api.get<EncryptionView>('/api/encryption'), [])
  const [plain, setPlain] = useState<Uint8Array | null>(null)
  const [busy, setBusy] = useState(false)
  const [attempt, setAttempt] = useState(0)
  const [error, setError] = useState<string | null>(null)
  const recipient = view.data?.recipient
  const unlocked = useUnlocked(recipient)

  /** With a key that is not kept in this tab: this one document, this once. */
  async function open(identity: string) {
    // Kept: the tab is unlocked now, and the effect below opens the document.
    if (isUnlocked(recipient)) return
    setBusy(true)
    setError(null)
    try {
      setPlain(await decrypt(await encryptedFile(id), identity))
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  // This tab is unlocked: the document opens without another touch.
  const shown = plain !== null
  useEffect(() => {
    if (shown || !unlocked) return
    const identity = heldKey(recipient)
    if (!identity) return
    let live = true
    encryptedFile(id)
      .then((file) => decrypt(file, identity))
      .then(
        (bytes) => live && setPlain(bytes),
        (e: unknown) => live && setError(message(e)),
      )
    return () => {
      live = false
    }
  }, [unlocked, recipient, id, shown, attempt])

  // The tab locked, on its own after five quiet minutes or by "Lock" anywhere: what is decrypted
  // here goes with the key, the download's copy too.
  const wasUnlocked = useRef(false)
  useEffect(() => {
    if (wasUnlocked.current && !unlocked) setPlain(null)
    wasUnlocked.current = unlocked
  }, [unlocked])

  // Reading is use: while a decrypted document is on screen, scrolling, typing and clicks keep
  // it there, so it does not vanish under the reader. A quiet tab locks: the kept key by its own
  // clock, and a document opened with a key that was not kept by the same five minutes here.
  useEffect(() => {
    if (!shown) return
    let quiet: ReturnType<typeof setTimeout> | undefined
    let last = 0
    const wait = () => {
      clearTimeout(quiet)
      if (!isUnlocked(recipient)) quiet = setTimeout(() => setPlain(null), UNLOCK_MINUTES * 60_000)
    }
    const used = () => {
      const now = Date.now()
      if (now - last < 10_000) return
      last = now
      if (isUnlocked(recipient)) heldKey(recipient)
      else wait()
    }
    wait()
    const events = ['pointerdown', 'keydown', 'wheel', 'touchmove', 'scroll'] as const
    events.forEach((name) => window.addEventListener(name, used, { passive: true, capture: true }))
    return () => {
      clearTimeout(quiet)
      events.forEach((name) => window.removeEventListener(name, used, { capture: true }))
    }
  }, [shown, unlocked, recipient])

  if (view.error) return <ErrorBox error={view.error} onRetry={view.reload} />
  if (!view.data) return <Loading />
  if (!view.data.enabled || !recipient) {
    return (
      <Notice kind="warn">
        This file is encrypted, but the encryption settings are missing. <Link to="/doctor">Doctor</Link> shows what to do.
      </Notice>
    )
  }
  if (plain) {
    const ownAge = isAgeFile(plain)
    return (
      <>
        <div className="unlocked-bar">
          <span className="muted">
            <Icon name="tierOpen" size={16} /> Decrypted in this browser only.
          </span>
          <span className="unlocked-actions">
            <Download bytes={plain} name={plainName(detail.doc.fileName)} ownAge={ownAge} />
            {/* A kept key has its Lock at the top of the page. */}
            {!unlocked && (
              <button type="button" onClick={() => setPlain(null)}>
                <Icon name="tierSealed" size={16} />
                Close
              </button>
            )}
          </span>
        </div>
        <Plain
          media={detail.media}
          name={plainName(detail.doc.fileName)}
          title={detail.doc.title}
          bytes={plain}
          instead={
            ownAge
              ? 'Download it: you get the age file you added, which still needs its own key.'
              : 'Download it: the file you get is decrypted.'
          }
        />
      </>
    )
  }
  return (
    <section className="panel locked">
      <p className="locked-head">
        <Icon name="tierSealed" size={28} />
        <strong>This document is encrypted.</strong>
      </p>
      {error && (
        <ErrorBox
          error={error}
          onRetry={
            unlocked
              ? () => {
                  setError(null)
                  setAttempt((n) => n + 1)
                }
              : undefined
          }
        />
      )}
      {busy || (unlocked && !error) ? (
        <Loading what="Decrypting" />
      ) : (
        !unlocked && <Unlock view={view.data} action="Unlock to view" offerKeep onKey={open} />
      )}
    </section>
  )
}

/** The decrypted file as a download, [ownAge] when it was an age file before chiro encrypted it. Its type says nothing, so the browser saves it and opens nothing. */
function Download({ bytes, name, ownAge }: { bytes: Uint8Array; name: string; ownAge: boolean }) {
  const ref = useRef<HTMLAnchorElement>(null)
  useBlobLink(ref, bytes as Uint8Array<ArrayBuffer>, 'application/octet-stream')
  return (
    <a ref={ref} className="button" download={name} title={ownAge ? `Download ${name}` : `Download ${name}, decrypted`}>
      <Icon name="download" size={16} />
      {ownAge ? 'Download' : 'Download decrypted'}
    </a>
  )
}

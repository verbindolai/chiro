// An encrypted document's viewer. The server sends the age file as it lies on its disk; this
// browser decrypts it with the owner's key and shows it from memory (plain.tsx).

import { useEffect, useRef, useState } from 'react'
import { api, message } from './api.ts'
import { useBlobLink, useLoad } from './hooks.ts'
import { Icon } from './icons.tsx'
import { Plain } from './plain.tsx'
import type { DocDetail, EncryptionView } from './types.ts'
import { ErrorBox, Link, Loading, Notice } from './ui.tsx'
import { encryptedFile, heldKey, plainName, useUnlocked } from './unlock.ts'
import { Unlock } from './unlockview.tsx'
import { decrypt } from './vaultkey.ts'

export function EncryptedViewer({ detail, id }: { detail: DocDetail; id: string }) {
  const view = useLoad(() => api.get<EncryptionView>('/api/encryption'), [])
  const [plain, setPlain] = useState<Uint8Array | null>(null)
  const [attempt, setAttempt] = useState(0)
  const [error, setError] = useState<string | null>(null)
  const recipient = view.data?.recipient
  const unlocked = useUnlocked(recipient)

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
  // it there, so it does not vanish under the reader. A quiet tab locks by the key's own clock.
  useEffect(() => {
    if (!shown) return
    let last = 0
    const used = () => {
      const now = Date.now()
      if (now - last < 10_000) return
      last = now
      heldKey(recipient)
    }
    const events = ['pointerdown', 'keydown', 'wheel', 'touchmove', 'scroll'] as const
    events.forEach((name) => window.addEventListener(name, used, { passive: true, capture: true }))
    return () => {
      events.forEach((name) => window.removeEventListener(name, used, { capture: true }))
    }
  }, [shown, recipient])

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
    return (
      <>
        <div className="unlocked-bar">
          <span className="muted">
            <Icon name="tierOpen" size={16} /> Decrypted in this browser only.
          </span>
            <Download bytes={plain} name={plainName(detail.doc.fileName)} />
        </div>
        <Plain
          media={detail.media}
          name={plainName(detail.doc.fileName)}
          title={detail.doc.title}
          bytes={plain}
          instead="Download it: the file you get is decrypted."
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
      <p className="muted">
        Unlock it with your passkey or the recovery key. It is only decrypted in this browser.
      </p>
      {!unlocked ? (
        <Unlock view={view.data} action="Unlock to view" />
      ) : error ? (
        <ErrorBox
          error={error}
          onRetry={() => {
            setError(null)
            setAttempt((n) => n + 1)
          }}
        />
      ) : (
        <Loading what="Decrypting" />
      )}
    </section>
  )
}

/** The decrypted file as a download. Its type says nothing, so the browser saves it and opens nothing. */
function Download({ bytes, name }: { bytes: Uint8Array; name: string }) {
  const ref = useRef<HTMLAnchorElement>(null)
  useBlobLink(ref, bytes as Uint8Array<ArrayBuffer>, 'application/octet-stream')
  return (
    <a ref={ref} className="button" download={name} title={`Download ${name}, decrypted`}>
      <Icon name="download" size={16} />
      Download decrypted
    </a>
  )
}

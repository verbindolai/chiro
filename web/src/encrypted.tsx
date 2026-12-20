// An encrypted document's viewer. The server sends the age file as it lies on its disk; this
// browser decrypts it with the owner's key and shows it from memory. The decrypted bytes are never
// opened as a page of their own: a PDF is drawn by pdf.js, an image is an <img>, text is text.

import { Suspense, lazy, useEffect, useRef, useState } from 'react'
import { api, message } from './api.ts'
import { useBlobLink, useLoad } from './hooks.ts'
import { Icon } from './icons.tsx'
import { Markdown } from './markdown.tsx'
import type { DocDetail, EncryptionView } from './types.ts'
import { ErrorBox, Link, Loading, Notice } from './ui.tsx'
import { encryptedFile, heldKey, isUnlocked, lock, plainName, UNLOCK_MINUTES, useUnlocked } from './unlock.ts'
import { Unlock } from './unlockview.tsx'
import { decrypt } from './vaultkey.ts'

const PdfCanvases = lazy(() => import('./pdfcanvas.tsx'))

/** The types an <img> may show from memory; anything else is a download. Never SVG. */
const IMAGE_TYPES: Record<string, string> = { png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', gif: 'image/gif', webp: 'image/webp', bmp: 'image/bmp' }

export function EncryptedViewer({ detail, id }: { detail: DocDetail; id: string }) {
  const view = useLoad(() => api.get<EncryptionView>('/api/encryption'), [])
  const [plain, setPlain] = useState<Uint8Array | null>(null)
  const [busy, setBusy] = useState(false)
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
  }, [unlocked, recipient, id, shown])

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
        This file is encrypted, and the vault has no encryption settings: only the recovery key opens it, with the age tool. See{' '}
        <Link to="/doctor">Doctor</Link>.
      </Notice>
    )
  }
  if (plain) {
    return (
      <>
        <div className="unlocked-bar">
          <span className="muted">
            <Icon name="tierOpen" size={16} /> Decrypted in this browser. chiro’s server cannot read it.
          </span>
          <span className="unlocked-actions">
            <Download bytes={plain} name={plainName(detail.doc.fileName)} />
            <button
              type="button"
              onClick={() => {
                lock()
                setPlain(null)
              }}
            >
              <Icon name="tierSealed" size={16} />
              Lock
            </button>
          </span>
        </div>
        <Plain detail={detail} bytes={plain} />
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
        Only your key opens it: a passkey that can unlock, or the recovery key. This browser fetches the encrypted file and decrypts it; the server
        sees neither the key nor the document.
      </p>
      {error && <ErrorBox error={error} />}
      {busy || (unlocked && !error) ? <Loading what="Decrypting" /> : <Unlock view={view.data} action="Unlock to view" onKey={open} />}
    </section>
  )
}

function Plain({ detail, bytes }: { detail: DocDetail; bytes: Uint8Array }) {
  const name = plainName(detail.doc.fileName)
  switch (detail.media) {
    case 'pdf':
      return (
        <Suspense fallback={<Loading />}>
          <PdfCanvases data={bytes} title={name} />
        </Suspense>
      )
    case 'image':
      return <PlainImage bytes={bytes} name={name} alt={detail.doc.title} />
    case 'markdown':
      return (
        <div className="panel">
          <Markdown source={withoutFrontmatter(new TextDecoder().decode(bytes))} />
        </div>
      )
    case 'text':
      return (
        <div className="panel">
          <pre className="extracted">{new TextDecoder().decode(bytes)}</pre>
        </div>
      )
    default:
      return <Notice>chiro does not show {name} in the browser. Download it: the file you get is decrypted.</Notice>
  }
}

function withoutFrontmatter(text: string): string {
  const found = /^---\r?\n[\s\S]*?\r?\n---\r?\n?/.exec(text)
  return found ? text.slice(found[0].length) : text
}

function PlainImage({ bytes, name, alt }: { bytes: Uint8Array; name: string; alt: string }) {
  const type = IMAGE_TYPES[name.split('.').pop()!.toLowerCase()]
  const ref = useRef<HTMLImageElement>(null)
  const [broken, setBroken] = useState(false)
  const shown = !!type && !broken
  useBlobLink(ref, bytes as Uint8Array<ArrayBuffer>, type ?? 'application/octet-stream', shown)
  if (!shown) return <Notice>The browser cannot show this image ({name}). Download it: the file you get is decrypted.</Notice>
  return (
    <div className="image-frame">
      <img ref={ref} alt={alt} onError={() => setBroken(true)} />
    </div>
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

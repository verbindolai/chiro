// A PDF this browser decrypted, drawn by pdf.js: page by page onto canvases. The bytes never
// become a page of their own (no frame, no new tab), so nothing in the PDF runs: pdf.js draws
// it, and neither its links nor its scripts are live. Loaded only when such a PDF is opened.

// The legacy build: the standard one calls functions that Safari has only since 26.2, and leaves the
// pages blank without them. Page and worker have to come from the same build.
import { GlobalWorkerOptions, getDocument, type PDFDocumentProxy } from 'pdfjs-dist/legacy/build/pdf.mjs'
import workerUrl from 'pdfjs-dist/legacy/build/pdf.worker.min.mjs?url'
import { useEffect, useRef, useState } from 'react'
import { message } from './api.ts'
import { Loading, Notice } from './ui.tsx'

GlobalWorkerOptions.workerSrc = workerUrl

/** Where vite.config.ts puts pdf.js's fonts, character maps and image decoders. */
const DATA = '/pdfjs/'

type Size = { width: number; height: number }

export default function PdfCanvases({ data, title, small, instead = 'Download it instead.' }: { data: Uint8Array; title: string; small?: boolean; instead?: string }) {
  const [doc, setDoc] = useState<PDFDocumentProxy | null>(null)
  const [sizes, setSizes] = useState<Size[]>([])
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    let gone = false
    // pdf.js takes the bytes it is given for itself: a copy, so the download still has them.
    const task = getDocument({
      data: data.slice(),
      // The app's content security policy allows no WebAssembly: the decoders written in JavaScript.
      useWasm: false,
      wasmUrl: `${DATA}wasm/`,
      standardFontDataUrl: `${DATA}standard_fonts/`,
      cMapUrl: `${DATA}cmaps/`,
      enableXfa: false,
    })
    task.promise.then(async (pdf) => {
      const all: Size[] = []
      for (let i = 1; i <= pdf.numPages; i++) {
        const view = (await pdf.getPage(i)).getViewport({ scale: 1 })
        all.push({ width: view.width, height: view.height })
      }
      if (gone) return
      setDoc(pdf)
      setSizes(all)
    }).catch((e: unknown) => {
      if (!gone) setError(message(e))
    })
    return () => {
      gone = true
      void task.destroy()
    }
  }, [data])

  if (error) return <Notice>The browser cannot draw this PDF ({error}). {instead}</Notice>
  if (!doc) return <Loading what="Drawing" />
  return (
    <div className={`pdf-pages${small ? ' small' : ''}`} role="document" aria-label={title}>
      {sizes.map((size, i) => (
        <PdfPage key={i} doc={doc} number={i + 1} count={sizes.length} size={size} instead={instead} />
      ))}
    </div>
  )
}

/** One page, drawn when it comes near the screen. */
function PdfPage({ doc, number, count, size, instead }: { doc: PDFDocumentProxy; number: number; count: number; size: Size; instead: string }) {
  const ref = useRef<HTMLCanvasElement>(null)
  const [near, setNear] = useState(number === 1)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    const canvas = ref.current
    if (!canvas || near) return
    const observer = new IntersectionObserver(
      (entries) => {
        if (entries.some((e) => e.isIntersecting)) setNear(true)
      },
      { rootMargin: '800px' },
    )
    observer.observe(canvas)
    return () => observer.disconnect()
  }, [near])

  useEffect(() => {
    const canvas = ref.current
    if (!canvas || !near) return
    let task: { cancel: () => void } | null = null
    let gone = false
    doc.getPage(number).then((page) => {
      if (gone) return
      // As many pixels as the screen shows, at most twice the layout's: sharp, and not a 100 MB canvas.
      const shown = Math.min(canvas.clientWidth || size.width, 1200)
      const scale = (shown * Math.min(2, window.devicePixelRatio || 1)) / size.width
      const viewport = page.getViewport({ scale })
      canvas.width = Math.round(viewport.width)
      canvas.height = Math.round(viewport.height)
      const render = page.render({ canvas, viewport })
      task = render
      return render.promise
    }).catch((e: unknown) => {
      // Leaving the page cancels its drawing, which is no error.
      if (!gone) setError(message(e))
    })
    return () => {
      gone = true
      task?.cancel()
    }
  }, [doc, number, near, size.width])

  if (error) return <Notice>The browser cannot draw page {number} of {count} ({error}). {instead}</Notice>
  return <canvas ref={ref} width={Math.round(size.width)} height={Math.round(size.height)} role="img" aria-label={`Page ${number} of ${count}`} />
}

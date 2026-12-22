// A document this browser decrypted, shown from memory. Its bytes are never opened as a page of
// their own: a PDF is drawn by pdf.js, an image is an <img>, text is text.

import { Suspense, lazy, useRef, useState } from 'react'
import { useBlobLink } from './hooks.ts'
import { Markdown } from './markdown.tsx'
import { extension, IMAGE_TYPES } from './offlineStore.ts'
import { ErrorBox, Loading, Notice } from './ui.tsx'

const PdfCanvases = lazy(() => import('./pdfcanvas.tsx').catch(() => ({
  default: () => <ErrorBox error="The PDF reader could not be loaded. Reload the page while chiro can be reached." />,
})))

/** [instead] says what to do with a file the browser does not show. */
export function Plain({ media, name, title, bytes, instead }: { media: string; name: string; title: string; bytes: Uint8Array; instead: string }) {
  switch (media) {
    case 'pdf':
      return (
        <Suspense fallback={<Loading />}>
          <PdfCanvases data={bytes} title={name} instead={instead} />
        </Suspense>
      )
    case 'image':
      return <PlainImage bytes={bytes} name={name} alt={title} instead={instead} />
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
      return <Notice>chiro does not show {name} in the browser. {instead}</Notice>
  }
}

function withoutFrontmatter(text: string): string {
  const found = /^---\r?\n[\s\S]*?\r?\n---\r?\n?/.exec(text)
  return found ? text.slice(found[0].length) : text
}

function PlainImage({ bytes, name, alt, instead }: { bytes: Uint8Array; name: string; alt: string; instead: string }) {
  const type = IMAGE_TYPES[extension(name)]
  const ref = useRef<HTMLImageElement>(null)
  const [broken, setBroken] = useState(false)
  const shown = !!type && !broken
  useBlobLink(ref, bytes as Uint8Array<ArrayBuffer>, type ?? 'application/octet-stream', shown)
  if (!shown) return <Notice>The browser cannot show this image ({name}). {instead}</Notice>
  return (
    <div className="image-frame">
      <img ref={ref} alt={alt} onError={() => setBroken(true)} />
    </div>
  )
}

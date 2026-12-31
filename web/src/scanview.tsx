import { useEffect, useId, useRef, useState, type CSSProperties, type KeyboardEvent, type PointerEvent, type ReactNode } from 'react'
import { message } from './api.ts'
import { count } from './format.ts'
import { useInView } from './hooks.ts'
import { Icon } from './icons.tsx'
import { drawPage, jpeg, turnCorners, usable, type Corners, type Point, type ScanPage } from './scan.ts'
import { ActionBar, ConfirmButton, ErrorBox } from './ui.tsx'

/** Pixels of the long side: a page in the list, and the photo whose corners are set. */
const SMALL = 480
const LARGE = 1400

/**
 * The photographed pages before they go to the inbox: add one, turn it, cut it out, move it, drop it.
 * Closing keeps them for later; only Discard and a finished upload drop them.
 */
export function ScanDialog({
  pages,
  onChange,
  onPhoto,
  onAdd,
  onClose,
}: {
  pages: readonly ScanPage[]
  onChange: (pages: readonly ScanPage[]) => void
  /** Opens the camera for one more page. */
  onPhoto: () => void
  /** Sends the pages: null when done, else what went wrong. */
  onAdd: () => Promise<string | null>
  onClose: () => void
}) {
  const [cutting, setCutting] = useState<number | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const cut = pages.find((p) => p.id === cutting)

  const change = (id: number, with_: Partial<ScanPage>) => onChange(pages.map((p) => (p.id === id ? { ...p, ...with_ } : p)))
  function move(from: number, by: number) {
    const next = [...pages]
    const [page] = next.splice(from, 1)
    if (page) next.splice(from + by, 0, page)
    onChange(next)
  }
  async function add() {
    setBusy(true)
    setError(null)
    const problem = await onAdd()
    if (problem) {
      setBusy(false)
      setError(problem)
    }
  }

  if (cut) {
    return (
      <Modal title="Cut out the page" onClose={() => setCutting(null)}>
        <Cutter
          key={cut.id}
          page={cut}
          onDone={(corners) => {
            change(cut.id, { corners })
            setCutting(null)
          }}
          onCancel={() => setCutting(null)}
        />
      </Modal>
    )
  }
  return (
    <Modal title={count(pages.length, 'page')} onClose={() => !busy && onClose()}>
      <ol className="scan-pages">
        {pages.map((page, i) => (
          <li key={page.id}>
            <PagePicture page={page} name={`Page ${i + 1}`} />
            <div className="scan-page-actions">
              <IconButton icon="chevronLeft" label={`Move page ${i + 1} forward`} disabled={busy || i === 0} onClick={() => move(i, -1)} />
              <IconButton icon="crop" label={`Cut out page ${i + 1}`} disabled={busy} onClick={() => setCutting(page.id)} />
              <IconButton icon="reload" label={`Turn page ${i + 1}`} disabled={busy} onClick={() => change(page.id, { turns: (page.turns + 1) % 4 })} />
              <IconButton
                icon="trash"
                label={`Remove page ${i + 1}`}
                disabled={busy}
                onClick={() => {
                  onChange(pages.filter((p) => p.id !== page.id))
                  if (pages.length === 1) onClose()
                }}
              />
              <IconButton icon="chevronRight" label={`Move page ${i + 1} back`} disabled={busy || i === pages.length - 1} onClick={() => move(i, 1)} />
            </div>
          </li>
        ))}
      </ol>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      <ActionBar>
        <ConfirmButton
          label="Discard"
          confirm="Discard"
          title={pages.length === 1 ? 'Discard this page?' : `Discard ${pages.length} pages?`}
          disabled={busy}
          onConfirm={() => {
            onChange([])
            onClose()
          }}
        >
          <p>The photos are not kept.</p>
        </ConfirmButton>
        <button type="button" disabled={busy} onClick={onPhoto}>
          <Icon name="camera" size={16} />
          Next page
        </button>
        <button type="button" className="primary" disabled={busy} aria-busy={busy} onClick={() => void add()}>
          {busy ? 'Adding…' : 'Add to the inbox'}
        </button>
      </ActionBar>
    </Modal>
  )
}

function IconButton({ icon, label, ...rest }: { icon: Parameters<typeof Icon>[0]['name']; label: string; disabled?: boolean; onClick: () => void }) {
  return (
    <button type="button" className="ghost icon-only" aria-label={label} title={label} {...rest}>
      <Icon name={icon} size={18} />
    </button>
  )
}

function Modal({ title, onClose, children }: { title: string; onClose: () => void; children: ReactNode }) {
  const ref = useRef<HTMLDialogElement>(null)
  const id = useId()
  useInView(ref)
  useEffect(() => {
    const dialog = ref.current
    if (dialog && !dialog.open) dialog.showModal()
  }, [])
  return (
    <dialog
      ref={ref}
      className="confirm-dialog scan-dialog"
      aria-labelledby={id}
      onCancel={(e) => {
        // A file picker closed without a photo sends its own `cancel` through here.
        if (e.target !== e.currentTarget) return
        e.preventDefault()
        onClose()
      }}
      // A phone's second Back in a row closes it without asking.
      onClose={(e) => e.target === e.currentTarget && onClose()}
    >
      <div className="dialog-body">
        <h2 id={id}>{title}</h2>
        {children}
      </div>
    </dialog>
  )
}

/** [page] drawn at most [max] pixels long, as an address for an <img>; the last one stays while the next is drawn. */
function usePicture(page: ScanPage, max: number): { url: string | null; error: string | null } {
  const [picture, setPicture] = useState<{ url: string | null; error: string | null }>({ url: null, error: null })
  const { photo, turns, corners } = page
  useEffect(() => {
    let gone = false
    let url: string | null = null
    drawPage({ id: 0, photo, turns, corners }, max)
      .then(jpeg)
      .then(
        (blob) => {
          if (gone) return
          url = URL.createObjectURL(blob)
          setPicture({ url, error: null })
        },
        (e) => !gone && setPicture({ url: null, error: message(e) }),
      )
    return () => {
      gone = true
      if (url) URL.revokeObjectURL(url)
    }
  }, [photo, turns, corners, max])
  return picture
}

function PagePicture({ page, name }: { page: ScanPage; name: string }) {
  const { url, error } = usePicture(page, SMALL)
  return <div className="scan-picture">{error ? <span className="muted">{error}</span> : url && <img src={url} alt={name} />}</div>
}

const CORNERS = ['Top left', 'Top right', 'Bottom right', 'Bottom left']
const START: Corners = [
  { x: 0.08, y: 0.08 },
  { x: 0.92, y: 0.08 },
  { x: 0.92, y: 0.92 },
  { x: 0.08, y: 0.92 },
]

/** The whole photo with four corners to put on the paper's. */
function Cutter({ page, onDone, onCancel }: { page: ScanPage; onDone: (corners: Corners | null) => void; onCancel: () => void }) {
  const [whole] = useState<ScanPage>(() => ({ ...page, corners: null }))
  const { url, error } = usePicture(whole, LARGE)
  const [corners, setCorners] = useState<Corners>(() => (page.corners ? turnCorners(page.corners, page.turns) : START))
  // The box has the photo's proportions, so that a corner's place on one is its place on the other.
  const [ratio, setRatio] = useState(0.75)
  const box = useRef<HTMLDivElement>(null)
  // From the finger to the middle of the corner it holds, so that the corner does not jump.
  const held = useRef<Point>({ x: 0, y: 0 })

  function put(i: number, p: Point) {
    const inside = (n: number) => Math.min(1, Math.max(0, n))
    setCorners((before) => {
      const next = before.map((c, k) => (k === i ? { x: inside(p.x), y: inside(p.y) } : c)) as unknown as Corners
      return usable(next) ? next : before
    })
  }
  function at(e: PointerEvent): Point {
    const r = box.current!.getBoundingClientRect()
    return { x: (e.clientX - r.left) / r.width, y: (e.clientY - r.top) / r.height }
  }
  function key(e: KeyboardEvent, i: number) {
    const step = e.shiftKey ? 0.05 : 0.005
    const by = { ArrowLeft: [-step, 0], ArrowRight: [step, 0], ArrowUp: [0, -step], ArrowDown: [0, step] }[e.key]
    if (!by) return
    e.preventDefault()
    put(i, { x: corners[i]!.x + by[0]!, y: corners[i]!.y + by[1]! })
  }

  return (
    <>
      <p>Drag the corners onto the corners of the paper. chiro cuts it out and pulls it straight.</p>
      {error && <ErrorBox error={error} />}
      {url && (
        <div className="scan-cutter">
          <div className="scan-cutter-box" ref={box} style={{ '--ratio': ratio } as CSSProperties}>
            <img
              src={url}
              alt="The photo"
              draggable={false}
              onLoad={(e) => setRatio(e.currentTarget.naturalWidth / e.currentTarget.naturalHeight)}
            />
            <svg viewBox="0 0 1 1" preserveAspectRatio="none" aria-hidden="true">
              <path className="scan-outside" fillRule="evenodd" d={`M0 0H1V1H0Z M${corners.map((p) => `${p.x} ${p.y}`).join('L')}Z`} />
              <polygon points={corners.map((p) => `${p.x},${p.y}`).join(' ')} />
            </svg>
            {corners.map((p, i) => (
              <button
                key={CORNERS[i]}
                type="button"
                className="scan-corner"
                aria-label={`${CORNERS[i]} corner, move with the arrow keys`}
                style={{ left: `${p.x * 100}%`, top: `${p.y * 100}%` }}
                onKeyDown={(e) => key(e, i)}
                onPointerDown={(e) => {
                  e.currentTarget.setPointerCapture(e.pointerId)
                  const finger = at(e)
                  held.current = { x: p.x - finger.x, y: p.y - finger.y }
                }}
                onPointerMove={(e) => {
                  if (!e.currentTarget.hasPointerCapture(e.pointerId)) return
                  const finger = at(e)
                  put(i, { x: finger.x + held.current.x, y: finger.y + held.current.y })
                }}
              />
            ))}
          </div>
        </div>
      )}
      <ActionBar>
        {page.corners && (
          <button type="button" onClick={() => onDone(null)}>
            Whole photo
          </button>
        )}
        <button type="button" onClick={onCancel}>
          Cancel
        </button>
        <button type="button" className="primary" disabled={!url} onClick={() => onDone(turnCorners(corners, -page.turns))}>
          Cut out
        </button>
      </ActionBar>
    </>
  )
}

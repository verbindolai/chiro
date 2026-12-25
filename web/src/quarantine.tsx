import { GUIDE } from './docs.ts'
import { useId, useState, type ReactNode } from 'react'
import { count, FLAG_NAMES, FLAG_WORDS, scriptLine, scriptsLine } from './format.ts'
import { Icon } from './icons.tsx'
import { WhyFlagged } from './planview.tsx'
import type { InjectionWhy, PdfFindings } from './types.ts'
import { DocsLink } from './ui.tsx'

/** Runs of hidden text shown before "Show all": enough to judge most files at a glance. */
const RUNS_SHOWN = 8

/**
 * A document in quarantine, said plainly: what chiro's checks found, each
 * with its evidence one click away, what that means for AI clients, and what the owner can do.
 * Nothing to show for a document without a flag.
 */
export function QuarantineBanner({
  flags,
  zone,
  pdf,
  injection,
  actions,
}: {
  flags: string[]
  zone: string
  /** What chiro's PDF check finds, item by item: the hidden text itself, scripts, patterns. */
  pdf?: PdfFindings | null
  /** Why the classifier flagged it. */
  injection?: InjectionWhy | null
  /** Not an attack, trash: what can be done here. */
  actions?: ReactNode
}) {
  const titleId = useId()
  if (flags.length === 0) return null
  const where =
    zone === 'inbox'
      ? 'After you file it, AI clients need your approval to read it.'
      : zone === 'trash'
        ? 'AI clients can’t see it in the trash.'
        : 'AI clients need your approval to read it.'
  return (
    <section className="quarantine-banner" aria-labelledby={titleId}>
      <h2 className="quarantine-title" id={titleId}>
        <Icon name="quarantine" size={20} />
        In quarantine
      </h2>
      <dl>
        <dt>Found</dt>
        <dd>
          <ul className="quarantine-found">
            {flags.map((f) => (
              <li key={f}>
                <Finding flag={f} pdf={pdf} injection={injection} />
              </li>
            ))}
          </ul>
        </dd>
        <dt>Means</dt>
        <dd>
          {where} <DocsLink to={GUIDE.injection} />
        </dd>
        {actions && (
          <>
            <dt>You can</dt>
            <dd className="quarantine-actions">{actions}</dd>
          </>
        )}
      </dl>
    </section>
  )
}

/** One flag: its name, what it means, and what chiro found for it, collapsed. */
function Finding({ flag, pdf, injection }: { flag: string; pdf?: PdfFindings | null; injection?: InjectionWhy | null }) {
  const scripts = pdf?.javascript ?? 0
  return (
    <>
      <p>
        <strong>{FLAG_NAMES[flag] ?? flag}.</strong>{' '}
        {flag === 'javascript' && scripts > 0
          ? `The PDF carries ${count(scripts, 'script')}.`
          : `${FLAG_WORDS[flag] ?? flag.replace(/_/g, ' ')}.`}
        {flag === 'javascript' && ' You can’t clear this flag.'}
      </p>
      {flag === 'hidden_text' && pdf?.hidden && pdf.hidden.length > 0 && <HiddenText pdf={pdf} />}
      {flag === 'javascript' && pdf && <Scripts pdf={pdf} />}
      {flag === 'injection_suspect' && (injection ? <WhyFlagged why={injection} /> : pdf && <Patterns pdf={pdf} />)}
    </>
  )
}

/**
 * The hidden text itself, run by run, with its page and why a reader does not see it.
 * It is the file's own text and untrusted: a text node, never HTML or a link, and whatever it says
 * to a model is only shown.
 */
export function HiddenText({ pdf, open = false }: { pdf: PdfFindings; open?: boolean }) {
  const runs = pdf.hidden ?? []
  const [all, setAll] = useState(false)
  const shown = all ? runs : runs.slice(0, RUNS_SHOWN)
  const more = runs.length - shown.length + (pdf.hiddenMore ?? 0)
  const pages = [...new Set(runs.map((r) => r.page))].sort((a, b) => a - b)
  const characters = pdf.hiddenCharacters ?? runs.reduce((n, r) => n + r.text.replace(/\s/g, '').length, 0)
  return (
    <details className="why-flagged" open={open}>
      <summary>
        {open ? 'The hidden text' : 'Show the hidden text'} <span className="muted">({count(characters, 'character')} on {pageList(pages, (pdf.hiddenMore ?? 0) > 0)})</span>
      </summary>
      <ol className="hidden-runs">
        {shown.map((r, i) => (
          <li key={i}>
            <span className="muted">
              Page {r.page}, {r.why}
            </span>
            <blockquote className="flag-passage">{r.text}</blockquote>
          </li>
        ))}
      </ol>
      {more > 0 && (
        <p className="muted">
          and {more} more
          {!all && runs.length > shown.length && (
            <>
              {' · '}
              <button type="button" className="link" onClick={() => setAll(true)}>
                show {runs.length - shown.length === more ? 'them' : `${runs.length - shown.length} of them`}
              </button>
            </>
          )}
        </p>
      )}
    </details>
  )
}

/**
 * The scripts of a PDF, for the owner to judge. As untrusted as the hidden text, and shown the same
 * way: text nodes, nothing runs. Scripts that differ only in numbers are one entry that opens.
 */
export function Scripts({ pdf, open = false }: { pdf: PdfFindings; open?: boolean }) {
  const groups = pdf.scripts ?? []
  const [all, setAll] = useState(false)
  if (groups.length === 0) return null
  const shown = all ? groups : groups.slice(0, RUNS_SHOWN)
  const more = pdf.scriptsMore ?? 0
  return (
    <details className="why-flagged" open={open}>
      <summary>
        {open ? 'The JavaScript' : 'Show the JavaScript'} <span className="muted">({scriptsLine(groups, more)})</span>
      </summary>
      <ol className="hidden-runs">
        {shown.map((g, i) => (
          <li key={i}>
            <span className="muted">
              {scriptLine(g)}
              {g.automatic && (
                <>
                  . <strong>Runs without a click.</strong>
                </>
              )}
            </span>
            <blockquote className="flag-passage script-text">{g.text || 'chiro can’t read this script.'}</blockquote>
            {(g.cut ?? 0) > 0 && <p className="muted">{count(g.cut!, 'more character')} left out</p>}
            {g.alike && g.alike.length > 0 && (
              <details>
                <summary className="muted">
                  {count(g.alike.length, 'more script')} that {g.alike.length === 1 ? 'differs' : 'differ'} only in numbers
                </summary>
                <blockquote className="flag-passage script-text">{g.alike.join('\n')}</blockquote>
              </details>
            )}
          </li>
        ))}
      </ol>
      {groups.length > shown.length && (
        <button type="button" className="link" onClick={() => setAll(true)}>
          show {groups.length - shown.length} more
        </button>
      )}
      {more > 0 && <p className="muted">{count(more, 'more script')} not shown</p>}
    </details>
  )
}

/** "page 1", "pages 1, 2 and 4", "pages 1, 3 and more". */
function pageList(pages: number[], more: boolean): string {
  if (pages.length === 1 && !more) return `page ${pages[0]}`
  const list = pages.map(String)
  if (more) return `pages ${list.join(', ')} and more`
  return `pages ${list.slice(0, -1).join(', ')} and ${list[list.length - 1]}`
}

/** What chiro's own patterns found, when the classifier gave no passage: hidden instructions, metadata, visible text. */
function Patterns({ pdf }: { pdf: PdfFindings }) {
  const found = [
    pdf.hiddenInstructions ? 'The hidden text reads like instructions to an AI model.' : null,
    pdf.metadata && pdf.metadata.length > 0
      ? `The PDF’s metadata (${pdf.metadata.join(', ')}) reads like instructions to an AI model.`
      : null,
    pdf.visible && pdf.visible.length > 0 ? `The visible text contains ${pdf.visible.join(', ')}.` : null,
  ].filter((s): s is string => s !== null)
  if (found.length === 0) return null
  return (
    <details className="why-flagged">
      <summary>Why? chiro’s patterns</summary>
      {found.length === 1 ? (
        <p>{found[0]}</p>
      ) : (
        <ul className="pattern-list">
          {found.map((s) => (
            <li key={s}>{s}</li>
          ))}
        </ul>
      )}
    </details>
  )
}

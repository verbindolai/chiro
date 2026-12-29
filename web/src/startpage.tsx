// The pages that stand alone before the app: the start while the server answers, no answer, and the
// locked offline documents. The wordmark stands at the same place on each, so one follows the other
// without a jump. index.html holds the first of them as plain HTML, for the time before the app runs.

import type { ReactNode } from 'react'
import { Wordmark } from './icons.tsx'

export function StartPage({ children, foot }: { children: ReactNode; foot?: ReactNode }) {
  return (
    <main className="start">
      <h1><Wordmark /></h1>
      {children}
      {foot && <footer className="start-foot">{foot}</footer>}
    </main>
  )
}

/** A thin line that moves, and after a moment also what it waits for: a quick start shows no text. */
export function Waiting({ what }: { what: string }) {
  return (
    <div className="start-wait" role="status">
      <span className="start-line" aria-hidden="true" />
      <p className="muted">{what}…</p>
    </div>
  )
}

/** One mirror in its list, a device or a folder: its name, what it holds, how many, and how it stands. */
export function MirrorLine({
  name,
  flag,
  what,
  holds,
  dot,
  state,
}: {
  name: string
  flag?: string
  what: string
  holds: string
  /** The dot's class; empty for a state that is neither good nor bad. */
  dot: string
  state: string
}) {
  return (
    <div className="mirror-line">
      <div>
        <strong>{name}</strong> {flag && <span className="flag">{flag}</span>}
        <div className="muted">{what}</div>
      </div>
      <span className="muted">{holds}</span>
      <span className="muted">
        {dot && <i className={`dot ${dot}`} aria-hidden="true" />}
        {state}
      </span>
    </div>
  )
}

/** Shows and hides what is retired, at the right of a list's heading; nothing when none is. */
export function RetiredToggle({ count, shown, onToggle }: { count: number; shown: boolean; onToggle: () => void }) {
  if (count === 0) return null
  return (
    <button type="button" className="ghost quiet" aria-expanded={shown} onClick={onToggle}>
      {shown ? 'Hide retired' : `${count} retired`}
    </button>
  )
}

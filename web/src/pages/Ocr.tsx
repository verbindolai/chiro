import { useEffect, useState } from 'react'
import { api, CHANGED, message } from '../api.ts'
import { count, folderName } from '../format.ts'
import { useLoad } from '../hooks.ts'
import type { JobStatus, OcrAnswer } from '../types.ts'
import { Empty, ErrorBox, Link, Loading, Notice, PageHeader } from '../ui.tsx'

/** OCR of filed documents: scans without text and images; one plan per document, for review. */
export default function Ocr() {
  const ocr = useLoad(() => api.get<OcrAnswer>('/api/ocr'), [])
  const [job, setJob] = useState<JobStatus | null>(null)
  const [error, setError] = useState<string | null>(null)
  const current = job ?? ocr.data?.job ?? null
  /** The finished job whose result the owner has put away. */
  const [closed, setClosed] = useState<string | null>(null)
  const running = current && (current.state === 'queued' || current.state === 'running')

  useEffect(() => {
    if (!running || !current) return
    const timer = window.setInterval(() => {
      api.get<JobStatus>(`/api/jobs/${current.id}`).then((next) => {
        setJob(next)
        // Its plans now wait: the navigation's counts load again.
        if (next.state === 'done' || next.state === 'failed') window.dispatchEvent(new Event(CHANGED))
      }, () => undefined)
    }, 2000)
    return () => window.clearInterval(timer)
  }, [running, current])

  // Files not checked yet: the server reads them in the background; ask again until it has.
  const unchecked = ocr.data?.unchecked ?? 0
  const { data: answer, reload } = ocr
  useEffect(() => {
    if (!answer?.unchecked) return
    // Once per answer: a new answer sets the next timer.
    const timer = window.setTimeout(reload, 3000)
    return () => window.clearTimeout(timer)
  }, [answer]) // oxlint-disable-line react-hooks/exhaustive-deps -- reload is a new function on every render

  async function start(ids: string[]) {
    setError(null)
    try {
      setJob(await api.post<JobStatus>('/api/ocr', { ids }))
    } catch (e) {
      setError(message(e))
    }
  }

  const data = ocr.data
  const pages = data?.candidates.reduce((sum, c) => sum + c.pages, 0) ?? 0
  return (
    <>
      <PageHeader
        title="OCR"
        description="You can’t search the text of these scans yet."
      >
        {data && data.available && data.candidates.length > 0 && (
          <button className="primary" disabled={!!running} onClick={() => void start([])}>
            OCR all {data.candidates.length}
          </button>
        )}
      </PageHeader>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      {ocr.error && <ErrorBox error={ocr.error} onRetry={ocr.reload} />}
      {!data && !ocr.error && <Loading />}
      {current && current.id !== closed && <JobView job={current} onClose={running ? undefined : () => setClosed(current.id)} />}
      {unchecked > 0 && (
        <p className="muted" role="status">
          Checking {unchecked} more file{unchecked === 1 ? '' : 's'} for a text layer…
        </p>
      )}
      {data && !data.available && <Notice kind="warn">OCR: {data.tools}</Notice>}
      {data && data.candidates.length === 0 && unchecked === 0 && <Empty icon="ocr">No filed document needs OCR.</Empty>}
      {data && data.candidates.length > 0 && (
        <>
          <p className="muted">
            <strong>
              {count(data.candidates.length, 'document')} · {count(pages, 'page')}
            </strong>
          </p>
          <table className="list phone-cards one-action">
            <tbody>
              {data.candidates.map((c) => (
                <tr key={c.doc.id ?? c.doc.path}>
                  <td>
                    {c.doc.id ? <Link to={`/documents/${c.doc.id}`}>{c.doc.title}</Link> : c.doc.title}
                    <div className="muted" title={c.doc.folder}>
                      {folderName(c.doc.folder)}
                    </div>
                  </td>
                  <td>
                    {c.need} · {count(c.pages, 'page')}
                  </td>
                  <td className="actions">
                    {c.doc.id && data.available && (
                      <button disabled={!!running} onClick={() => void start([c.doc.id!])}>
                        OCR
                      </button>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
      {data && data.off.length > 0 && (
        <p className="muted">
          {count(data.off.length, 'document')} skipped: {[...new Set(data.off.map((o) => folderName(o.offBy ?? '')))].join(', ')}{' '}
          {new Set(data.off.map((o) => o.offBy)).size === 1 ? 'is' : 'are'} set to “No OCR” (folder settings).
        </p>
      )}
      {data && data.available && <p className="muted small-print">{data.tools}</p>}
    </>
  )
}

export function JobView({ job, onClose }: { job: JobStatus; onClose?: () => void }) {
  const pct = job.total > 0 ? Math.round((100 * job.done) / job.total) : 0
  return (
    <Notice kind={job.state === 'failed' ? 'error' : job.state === 'done' ? 'ok' : 'info'} onClose={onClose}>
      <strong>
        {job.title}: {job.state}
      </strong>
      {job.total > 0 && (
        <div className="progress" role="progressbar" aria-valuenow={pct} aria-valuemin={0} aria-valuemax={100}>
          <span style={{ width: `${pct}%` }} />
        </div>
      )}
      {job.current && <span className="muted">{job.current}</span>}
      {job.message && <span>{job.message}</span>}
      {job.plans.length > 0 && (
        <span>
          <Link to="/plans">{count(job.plans.length, 'plan')} to review</Link>
        </span>
      )}
      {job.errors.map((e, i) => (
        <span key={i} className="muted">
          {e}
        </span>
      ))}
    </Notice>
  )
}

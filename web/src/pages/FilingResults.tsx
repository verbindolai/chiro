import { useState } from 'react'
import { api, message, query } from '../api.ts'
import { FILING_RESULTS } from '../docs.ts'
import { emptyRule, missed, monthName, ofAll, SOURCES } from '../filing.ts'
import { count } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { RuleDialog } from '../ruleform.tsx'
import type { FilingResults as Results, FilingRule, FilingSource } from '../types.ts'
import { ConfirmButton, DocsLink, Empty, ErrorBox, FolderName, Loading, Notice } from '../ui.tsx'

const FIELDS: [Exclude<keyof FilingSource, 'source' | 'folder' | 'category'>, string][] = [
  ['type', 'Type'],
  ['correspondent', 'Correspondent'],
  ['title', 'Title'],
  ['date', 'Date'],
  ['tags', 'Tags'],
]

/** How good the suggestions in the inbox were, in counts: the owner files few documents a month. */
export default function FilingResults() {
  const [months, setMonths] = useState('3')
  const loaded = useLoad(() => api.get<Results>(`/api/filing/results${query({ months })}`), [months])
  const [making, setMaking] = useState<FilingRule | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const data = loaded.data

  async function deleteResults(): Promise<string | null> {
    try {
      await api.del('/api/filing/results')
      setNotice('Deleted the results.')
      return null
    } catch (e) {
      return message(e)
    } finally {
      loaded.reload()
    }
  }

  async function saveNumbers() {
    setError(null)
    try {
      save('chiro-filing-numbers.json', JSON.stringify(await api.get<unknown>('/api/filing/results/numbers'), null, 2))
    } catch (e) {
      setError(message(e))
    }
  }

  if (!data) return loaded.error ? <ErrorBox error={loaded.error} onRetry={loaded.reload} /> : <Loading />
  const fields = FIELDS.filter(([key]) => data.sources.some((s) => s[key].of > 0))
  return (
    <>
      {loaded.error && <ErrorBox error={loaded.error} onRetry={loaded.reload} />}
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      {notice && <Notice kind="ok" onClose={() => setNotice(null)}>{notice}</Notice>}
      {!data.recorded && (
        <section className="panel">
          <Empty icon="inbox">Nothing to count yet. chiro notes for each document you file from the inbox whether its suggestion was right.</Empty>
        </section>
      )}
      {data.recorded && (
        <section className="panel">
          <div className="section-head results-head">
            <h2>
              {data.filed
                ? `chiro suggested the right folder for ${data.right} of ${count(data.filed, 'document')}`
                : 'No documents filed in this period'}
            </h2>
            <select aria-label="Period" value={months} onChange={(e) => setMonths(e.target.value)}>
              <option value="3">Last 3 months</option>
              <option value="12">Last 12 months</option>
              <option value="">All</option>
            </select>
          </div>
          {data.filed > 0 && <p className="muted">{missed(data)}</p>}
          {data.unknown > 0 && (
            <p className="muted">{count(data.unknown, 'more document')} came in before chiro kept its suggestions, and can’t be counted.</p>
          )}
          {data.filed > 0 && (
            <div className="results-pair">
              {data.sources.length > 0 && (
                <div>
                  <h3>Who was right</h3>
                  <table className="list results-table">
                    <thead>
                      <tr>
                        <th scope="col">Suggested by</th>
                        <th scope="col">Right folder</th>
                        <th scope="col">Right category</th>
                      </tr>
                    </thead>
                    <tbody>
                      {data.sources.map((s) => (
                        <tr key={s.source}>
                          <th scope="row">{SOURCES[s.source]}</th>
                          <td>{ofAll(s.folder)}</td>
                          <td>{ofAll(s.category)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                  <p className="muted results-note">Each counts for every document it had an answer for, also where another took its place.</p>
                </div>
              )}
              <div>
                <h3>By month</h3>
                <table className="list results-table">
                  <thead>
                    <tr>
                      <th scope="col">Month</th>
                      <th scope="col">Filed</th>
                      <th scope="col">Right</th>
                      <th scope="col">Changed</th>
                      <th scope="col">No folder</th>
                    </tr>
                  </thead>
                  <tbody>
                    {data.months.map((m) => (
                      <tr key={m.month}>
                        <th scope="row">{monthName(m.month)}</th>
                        <td>{m.filed}</td>
                        <td>{m.right}</td>
                        <td>{m.changed}</td>
                        <td>{m.none}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}
        </section>
      )}
      {data.corrected.length > 0 && (
        <section className="panel">
          <h2>Corrected most often</h2>
          <ul className="rule-list">
            {data.corrected.map((c) => (
              <li key={`${c.number} ${c.to}`} className="row results-corrected">
                <span className="results-move">
                  {c.from ? <FolderName path={c.from} tab /> : <span>{c.number}, a folder that is gone</span>}
                  <span className="muted">→</span>
                  <FolderName path={c.to} tab />
                </span>
                <span className="muted">{count(c.times, 'time')}</span>
                <button type="button" className="ghost" onClick={() => setMaking({ ...emptyRule(), folder: c.to })}>
                  Make a rule…
                </button>
              </li>
            ))}
          </ul>
        </section>
      )}
      {fields.length > 0 && (
        <section className="panel">
          <h2>Other fields kept as suggested</h2>
          <table className="list results-table results-fields">
            <thead>
              <tr>
                <th scope="col">Field</th>
                {data.sources.map((s) => (
                  <th key={s.source} scope="col">
                    {SOURCES[s.source]}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {fields.map(([key, label]) => (
                <tr key={key}>
                  <th scope="row">{label}</th>
                  {data.sources.map((s) => (
                    <td key={s.source}>{ofAll(s[key])}</td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </section>
      )}
      <section className="panel results-foot">
        <p className="muted">
          <Icon name="lock" size={16} />
          <span>
            Kept in your vault. AI clients, providers and mirrors never get it. <DocsLink to={FILING_RESULTS}>What is recorded</DocsLink>
          </span>
        </p>
        {data.recorded && (
          <div className="results-actions">
            <button type="button" className="ghost" onClick={() => void saveNumbers()}>
              Save numbers
            </button>
            <ConfirmButton label="Delete results…" confirm="Delete" className="ghost" danger title="Delete all results?" onConfirm={deleteResults}>
              <p>All counts go. Your documents and rules stay as they are. Backups made until now still have them.</p>
            </ConfirmButton>
          </div>
        )}
      </section>
      {making && (
        <RuleDialog
          rule={making}
          onSaved={(name) => setNotice(`Saved the rule “${name}”. It holds for new documents.`)}
          onClose={() => setMaking(null)}
        />
      )}
    </>
  )
}

/** Hands the owner [text] as a file. */
function save(name: string, text: string) {
  const url = URL.createObjectURL(new Blob([text], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = name
  link.click()
  URL.revokeObjectURL(url)
}

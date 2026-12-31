import { GUIDE } from '../docs.ts'
import { useState } from 'react'
import { api, message } from '../api.ts'
import type { Coverage, DocSummary, Names, Overview as OverviewData, SetupState, VaultFacts } from '../types.ts'
import { bytes, count, formatDate, grouped, relative } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { greeting, waiting, waitingLine } from '../names.ts'
import { Icon, type IconName } from '../icons.tsx'
import { DocListHead, DocRow, DocsLink, Empty, ErrorBox, Link, Loading, PageHeader, TierBadge } from '../ui.tsx'
import { PushHint } from '../pushes.tsx'
import { SETUP_STEPS } from '../setup.ts'

export default function Overview({ names }: { names: Names }) {
  const overview = useLoad(() => api.get<OverviewData>('/api/overview'), [])
  const recent = useLoad(() => api.get<DocSummary[]>('/api/recent?limit=8'), [])
  const data = overview.data

  return (
    <>
      <PageHeader title={greeting(names.owner)} description={names.owner && data ? waitingLine(data) : undefined} />
      {overview.error && <ErrorBox error={overview.error} onRetry={overview.reload} />}
      {!data && !overview.error && <Loading />}
      {data && (
        <div className="overview">
          <div className="overview-main">
            <SetupCard />
            <PushHint onChanged={overview.reload} />
            <section className="needs" aria-labelledby="needs-title">
              <h2 id="needs-title">Needs you</h2>
              {waiting(data) === 0 ? (
                <p className="needs-none">
                  <Icon name="check" />
                  {data.filed > 0 ? 'All done. Nothing waits for you.' : 'Nothing waits for you.'}
                </p>
              ) : (
                <>
                  <Need
                    to="/inbox"
                    icon="inbox"
                    count={data.inbox}
                    one="document in the inbox"
                    many="documents in the inbox"
                    quarantine={(data.quarantinedInbox ?? 0) > 0 ? `${grouped(data.quarantinedInbox!)} of them in quarantine` : undefined}
                  />
                  <Need
                    to="/requests"
                    icon="approvals"
                    count={data.pendingApprovals}
                    one="request waits for your approval"
                    many="requests wait for your approval"
                  />
                  <Need
                    to="/plans"
                    icon="plans"
                    count={data.pendingPlans}
                    one="plan to review"
                    many="plans to review"
                    note={data.clientPlans > 0 ? `${grouped(data.clientPlans)} from clients` : undefined}
                  />
                  {(data.doctor?.open ?? 0) > 0 && (
                    <Need
                      to="/doctor"
                      icon="doctor"
                      count={data.doctor!.open}
                      one="thing the doctor found"
                      many="things the doctor found"
                      note={`checked ${relative(data.doctor!.finished)}`}
                    />
                  )}
                  {(data.quarantined ?? 0) > 0 && (
                    <Need
                      to="/vault?quarantine=true"
                      icon="quarantine"
                      count={data.quarantined ?? 0}
                      one="filed document in quarantine"
                      many="filed documents in quarantine"
                    />
                  )}
                </>
              )}
            </section>

            <section aria-labelledby="recent-title">
              <div className="section-head">
                <h2 id="recent-title">Filed lately</h2>
                <Link to="/vault?sort=newest" className="small-link">
                  All in the Vault
                </Link>
              </div>
              {recent.error && <ErrorBox error={recent.error} onRetry={recent.reload} />}
              {!recent.data && !recent.error && <Loading />}
              {recent.data?.length === 0 && (
                // A new vault: the way to its first documents, not only that there are none.
                <Empty
                  icon="file"
                  action={
                    data.inbox > 0 ? (
                      <Link to="/inbox" className="button primary">
                        Open the inbox
                      </Link>
                    ) : (
                      <>
                        <Link to="/inbox" className="button primary">
                          Add files
                        </Link>
                        <Link to="/import" className="button">
                          Import a folder
                        </Link>
                      </>
                    )
                  }
                >
                  {data.inbox > 0
                    ? `Nothing filed yet; ${data.inbox === 1 ? 'one document waits' : `${grouped(data.inbox)} documents wait`} in the inbox.`
                    : 'Nothing filed yet.'}
                </Empty>
              )}
              {recent.data && recent.data.length > 0 && (
                <div className="doc-list">
                  <DocListHead />
                  {recent.data.map((d) => (
                    <DocRow key={d.id ?? d.path} doc={d} />
                  ))}
                </div>
              )}
            </section>
          </div>

          <aside className="surface overview-side" aria-label="The vault">
            <h2>{names.vault ?? 'Vault'}</h2>
            <p className="overview-total">
              <span className="big-number">{grouped(data.filed)}</span> {data.filed === 1 ? 'document' : 'documents'} filed
            </p>
            <TierBar tiers={data.tiers} />
            {data.facts && <Facts data={data} facts={data.facts} />}

            <h2>Background work</h2>
            <Services data={data} />
            <p className="muted small">
              Last sync <span title={data.lastSync ?? ''}>{data.lastSync ? relative(data.lastSync) : 'not yet'}</span>
              {' · '}full scan <span title={data.lastFullScan ?? ''}>{data.lastFullScan ? relative(data.lastFullScan) : 'not yet'}</span>
            </p>
          </aside>
        </div>
      )}
      {data && (
        <p className="muted small-print">
          Vault folder “{data.vault}” ·{' '}
          <Link to="/setup">Setup steps</Link>
          {!names.vault && !names.owner && (
            <>
              {' · '}
              <Link to="/server#names">Name this vault</Link>
            </>
          )}
        </p>
      )}
    </>
  )
}

/**
 * The setup's checklist: on a vault the setup made, until every step is done or the
 * owner hides it. The steps page has them all, from the footer too.
 */
function SetupCard() {
  const setup = useLoad(() => api.get<SetupState>('/api/setup'), [])
  const [error, setError] = useState<string | null>(null)
  const data = setup.data
  if (!data?.card) return null
  function hide() {
    setError(null)
    api.post('/api/setup/card', { hidden: true }).then(setup.reload, (e: unknown) => setError(message(e)))
  }
  const done = data.steps.filter((s) => s.done).length
  const next = data.steps.find((s) => !s.done)
  return (
    <section className="surface setup-card" aria-labelledby="setup-card-title">
      <div className="section-head">
        <h2 id="setup-card-title">
          Setup: {done} of {data.steps.length} done
        </h2>
        <button type="button" className="ghost small" onClick={hide}>
          Hide
        </button>
      </div>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      <ol className="setup-checklist">
        {SETUP_STEPS.map((s) => {
          const step = data.steps.find((x) => x.id === s.id)
          return (
            <li key={s.id} className={step?.done ? 'done' : ''}>
              <span className="setup-mark" aria-hidden="true">
                {step?.done ? <Icon name="check" size={14} /> : null}
              </span>
              <Link to={`/setup?step=${s.id}`}>{s.title}</Link>
              {step?.done && <span className="visually-hidden"> (done)</span>}
            </li>
          )
        })}
      </ol>
      {next && (
        <Link to={`/setup?step=${next.id}`} className="button primary">
          Continue: {SETUP_STEPS.find((s) => s.id === next.id)?.title}
        </Link>
      )}
    </section>
  )
}

/** One thing that waits for the owner: the count, what it is, and the way there. Zero is grey. */
function Need({
  to,
  icon,
  count,
  one,
  many,
  note,
  quarantine,
}: {
  to: string
  icon: IconName
  count: number
  one: string
  many: string
  note?: string
  quarantine?: string
}) {
  const zero = count === 0
  return (
    <Link to={to} className={`need${zero ? ' zero' : ''}`}>
      <Icon name={icon} />
      <span className="need-count">{grouped(count)}</span>
      <span className="need-label">
        {count === 1 ? one : many}
        {note && <span className="need-note">{note}</span>}
        {quarantine && (
          <span className="need-note quarantine-note">
            <Icon name="quarantine" size={14} />
            {quarantine}
          </span>
        )}
      </span>
      {!zero && <span className="button need-go">Review</span>}
    </Link>
  )
}

type Service = { label: string; value?: string | null; lacking: string; to?: string }

/** The workers as a list of dots: green runs, grey is off. What "off" costs is one click away. */
function Services({ data }: { data: OverviewData }) {
  const services: Service[] = [
    { label: 'OCR', value: data.ocr, lacking: 'You can’t search the text of new scans.' },
    { label: 'Semantic search', value: data.semanticSearch, lacking: 'Search only finds exact words, not their meaning.' },
    { label: 'Personal-data detection', value: data.piiDetection, lacking: 'Cloud clients only see Open documents.' },
    { label: 'Injection classifier', value: data.injection, lacking: 'Only simple patterns check new files for hidden instructions.' },
    { label: 'Known secrets', value: data.knownSecrets, lacking: 'Your own names and numbers are not always replaced.' },
    { label: 'Pushes', value: data.pushes ? 'configured' : null, lacking: 'Your phone doesn’t tell you about new approvals.' },
    {
      label: 'Backups',
      value: data.backup === 'ok' ? `last ${relative(data.backupAt)}` : data.backup,
      lacking: !data.backup
        ? 'Your documents are only on this server.'
        : data.backup.startsWith('failed')
          ? 'The last backup failed. You still have the older ones.'
          : 'There is no recent backup.',
      to: '/backups',
    },
  ]
  const lacking = services.filter((s) => stateOf(s.value) === 'off' || stateOf(s.value) === 'bad')
  return (
    <>
      <dl className="services">
        {services.map((s) => {
          const state = stateOf(s.value)
          return (
            <div key={s.label} className={`service service-${state}`} title={state === 'off' || state === 'bad' ? s.lacking : undefined}>
              <dt>
                <span className={`dot dot-${state}`} aria-hidden="true" />
                {s.to ? <Link to={s.to}>{s.label}</Link> : s.label}
              </dt>
              <dd>{s.value ?? 'off'}</dd>
            </div>
          )
        })}
      </dl>
      {lacking.length > 0 && (
        <p className="muted small">
          <DocsLink to={GUIDE.background}>What these do</DocsLink>
        </p>
      )}
    </>
  )
}

function stateOf(value?: string | null): 'off' | 'ok' | 'bad' | 'busy' {
  if (!value || /^(off|not configured)/.test(value)) return 'off'
  if (/^(ready|idle|configured|\d+ entries|last )/.test(value)) return 'ok'
  if (/^(waiting|unavailable|unusable|failed|overdue|no backup)/.test(value)) return 'bad'
  return 'busy'
}

function TierBar({ tiers }: { tiers: OverviewData['tiers'] }) {
  const total = tiers.reduce((sum, t) => sum + t.documents, 0)
  // Nothing filed: "Filed lately" says so, with the way to the first documents.
  if (total === 0) return null
  return (
    <>
      <div className="tier-bar" role="img" aria-label="Filed documents by tier">
        {tiers
          .filter((t) => t.documents > 0)
          .map((t) => (
            <span
              key={t.tier}
              className={`tier-fill tier-${t.tier}`}
              style={{ flexGrow: t.documents }}
              title={`${t.name}: ${grouped(t.documents)}`}
            />
          ))}
      </div>
      <ul className="tier-legend">
        {tiers.map((t) => (
          <li key={t.tier}>
            <Link to={`/vault?tier=${t.tier}`}>
              <TierBadge tier={t.tier} />
              <span className="tier-count">{grouped(t.documents)}</span>
            </Link>
          </li>
        ))}
      </ul>
    </>
  )
}

/** Each kind of file, one and many. */
const KINDS: Record<string, [string, string]> = {
  pdf: ['PDF', 'PDFs'],
  image: ['image', 'images'],
  markdown: ['Markdown note', 'Markdown notes'],
  other: ['other file', 'other files'],
}

/** A few facts about the vault: the folders, the inbox and trash, sizes; the rest one click away. */
function Facts({ data, facts }: { data: OverviewData; facts: VaultFacts }) {
  const text = facts.text
  const versions = Object.entries(facts.notesVersions)
  return (
    <>
      <dl className="facts vault-facts">
        <dt>Folders</dt>
        <dd>
          {count(facts.areas, 'area')} · {count(facts.categories, 'category', 'categories')} · {count(facts.ids, 'ID')}
        </dd>
        <dt>Inbox</dt>
        <dd>
          {count(facts.inbox, 'document')}
          {facts.inbox > 0 && <span className="muted"> · {bytes(facts.inboxBytes)}</span>}
        </dd>
        <dt>Trash</dt>
        <dd>
          {count(facts.trash, 'document')}
          {facts.trash > 0 && <span className="muted"> · {bytes(facts.trashBytes)}</span>}
        </dd>
        <dt>Size</dt>
        <dd>
          {bytes(facts.filedBytes)} filed <span className="muted">· {bytes(facts.totalBytes)} in all</span>
        </dd>
      </dl>
      <details className="vault-facts-more">
        <summary>More about the vault</summary>
        <dl className="facts vault-facts">
          <dt>Kinds</dt>
          <dd>
            {Object.entries(facts.kinds)
              .map(([kind, n]) => (KINDS[kind] ? count(n, ...KINDS[kind]) : `${grouped(n)} ${kind}`))
              .join(' · ') || 'none'}
          </dd>
          <dt>Types</dt>
          <dd>{count(facts.types, 'type')}</dd>
          {facts.oldest && (
            <>
              <dt>Dated</dt>
              <dd>
                {formatDate(facts.oldest)} to {formatDate(facts.newest)}
              </dd>
            </>
          )}
          <dt>Text</dt>
          <dd>
            {text.files === 0
              ? 'no scans or images'
              : `${grouped(text.withText + text.ocr)} of ${count(text.files, 'scan or image', 'scans and images')} have text`}
            {text.ocr > 0 && <span className="muted"> · {grouped(text.ocr)} by chiro’s OCR</span>}
            {text.needOcr > 0 && (
              <>
                {' · '}
                <Link to="/ocr">{grouped(text.needOcr)} need OCR</Link>
              </>
            )}
            {text.noText > 0 && <span className="muted"> · {grouped(text.noText)} without any</span>}
            {text.unchecked > 0 && <span className="muted"> · {grouped(text.unchecked)} not checked yet</span>}
          </dd>
          <CoverageRow label="Personal data" coverage={data.piiCoverage} verb="analysed" />
          <CoverageRow label="Injection check" coverage={data.injectionCoverage} verb="checked" />
          <dt>Format</dt>
          <dd>
            vault format {facts.format}
            {versions.length > 1 && (
              <span className="muted">
                {' '}
                · notes files {versions.map(([v, n]) => `${grouped(n)} at ${v}`).join(', ')}
              </span>
            )}
          </dd>
        </dl>
      </details>
    </>
  )
}

function CoverageRow({ label, coverage, verb }: { label: string; coverage?: Coverage | null; verb: string }) {
  if (!coverage) return null
  return (
    <>
      <dt>{label}</dt>
      <dd>
        {grouped(coverage.done)} of {count(coverage.of, 'document')} {verb}
      </dd>
    </>
  )
}

import { useEffect, useId, useRef, useState, type ReactNode, type Ref } from 'react'
import { api, message } from '../api.ts'
import { GUIDE } from '../docs.ts'
import { count, RELEASE, tierName } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { draftOf, emptyRule, redacts, requestOf, ruleApplies, settingLines, tierExtras, type PolicyDraft, type RuleDraft } from '../policyForm.ts'
import type { Done, EncryptionView, PoliciesAnswer, PolicySettings, TierImpact, TierView } from '../types.ts'
import { ActionBar, ConfirmButton, DocsLink, ErrorBox, FormPage, Link, Loading, Notice, PageHeader, TierBadge } from '../ui.tsx'

/** The release words in the order of the selects, most open first. */
const RELEASES = ['full', 'redacted', 'approve', 'approve_redacted', 'deny']

function releaseWords(value: string): string {
  return RELEASE[value] ?? value
}

/**
 * The policies as one form: tiers, rules and settings, reviewed before
 * they are saved. The whole file stays editable as text below it.
 */
export default function Policies() {
  const policies = useLoad(() => api.get<PoliciesAnswer>('/api/policies'), [])
  const encryption = useLoad(() => api.get<EncryptionView>('/api/encryption'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const [textOpen, setTextOpen] = useState(false)
  const textRef = useRef<HTMLDetailsElement>(null)

  function saved(msg: string) {
    setNotice(msg)
    policies.reload()
    encryption.reload()
    window.scrollTo({ top: 0, behavior: 'smooth' })
  }

  function openText() {
    setTextOpen(true)
    requestAnimationFrame(() => textRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' }))
  }

  return (
    <FormPage
      header={
        <PageHeader
          title="Policies"
          description="Which documents AI clients can see, and how much of them."
          docs={GUIDE.tiers}
        />
      }
    >
      {notice && <Notice kind="ok" onClose={() => setNotice(null)}>{notice}</Notice>}
      {policies.error && <ErrorBox error={policies.error} onRetry={policies.reload} />}
      {!policies.data && !policies.error && <Loading />}
      {policies.data && (
        <>
          <PolicyForm key={policies.data.sha256} p={policies.data} encryptionOff={encryption.data?.enabled === false} onSaved={saved} onText={openText} />
          <TextEditor
            key={`text-${policies.data.sha256}`}
            ref={textRef}
            p={policies.data}
            open={textOpen}
            onToggle={() => setTextOpen(!textOpen)}
            onSaved={saved}
          />
        </>
      )}
    </FormPage>
  )
}

function PolicyForm({
  p,
  encryptionOff,
  onSaved,
  onText,
}: {
  p: PoliciesAnswer
  /** The main switch is off, on the Encryption page. */
  encryptionOff: boolean
  onSaved: (message: string) => void
  onText: () => void
}) {
  const [initial] = useState(() => draftOf(p))
  const [d, setD] = useState<PolicyDraft>(initial)
  const [impact, setImpact] = useState<TierImpact | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const reviewRef = useRef<HTMLDivElement>(null)
  const request = requestOf(d, p)
  const changed = JSON.stringify(request) !== JSON.stringify(requestOf(initial, p))
  const limits = p.formLimits ?? {}

  // What a review found, in view above the actions.
  useEffect(() => {
    if (impact || error) reviewRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
  }, [impact, error])

  function edit(next: PolicyDraft) {
    setD(next)
    setImpact(null)
    setError(null)
  }

  async function review() {
    setError(null)
    setBusy(true)
    try {
      setImpact(await api.post<TierImpact>('/api/policies/form/check', request))
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  async function save(confirm: boolean) {
    setError(null)
    setBusy(true)
    try {
      const done = await api.put<Done>('/api/policies/form', { ...request, confirm })
      onSaved(done.message ?? 'Saved.')
    } catch (e) {
      setError(message(e))
      setImpact(null)
    } finally {
      setBusy(false)
    }
  }

  const reviewed = impact !== null && impact.errors.length === 0
  const loosens = (impact?.releases ?? []).some((r) => r.looser)
  const reveals = (impact?.revealOn ?? []).length > 0
  const confirmWords =
    impact && impact.looser > 0
      ? `Save, loosening ${count(impact.looser, 'document')}`
      : loosens
        ? 'Save, giving clients more'
        : reveals
          ? 'Save, allowing single values'
          : (impact?.encryption ?? []).some((c) => c.asks)
            ? 'Save, changing what is encrypted'
            : null

  return (
    <form
      className="policy-form"
      onSubmit={(e) => {
        e.preventDefault()
        if (changed && !busy) void review()
      }}
    >
      <Tiers
        offline={p.offlinePreview ?? false}
        encryptionOff={encryptionOff}
        d={d}
        initial={initial}
        limit={limits.tiers}
        onChange={(tiers) => edit({ ...d, tiers })}
        onText={onText}
      />
      <Rules d={d} initial={initial} p={p} limit={limits.rules} onChange={(rules) => edit({ ...d, rules })} onText={onText} />
      <Settings d={d} initial={initial} onChange={(settings) => edit({ ...d, settings })} />
      <div ref={reviewRef} className="policy-review" aria-live="polite">
        {error && <ErrorBox error={error} onClose={() => setError(null)} />}
        {impact && <Impact impact={impact} tiers={d.tiers} />}
      </div>
      {changed && (
        <div className="policy-actions">
          <ActionBar
            start={
              <span className="muted">
                {reviewed ? 'Nothing is saved until you save.' : 'Review your changes to see what they do.'}
              </span>
            }
          >
            <button type="button" onClick={() => edit(initial)}>
              Discard changes
            </button>
            {reviewed ? (
              confirmWords ? (
                <ConfirmButton label="Save" title="Save these policies?" confirm={confirmWords} className="primary" disabled={busy} onConfirm={() => save(true)}>
                  <p>The review above shows what changes for your documents.</p>
                </ConfirmButton>
              ) : (
                <button type="button" className="primary" disabled={busy} onClick={() => void save(false)}>
                  Save
                </button>
              )
            ) : (
              <button type="submit" className="primary" disabled={busy}>
                Review changes
              </button>
            )}
          </ActionBar>
        </div>
      )}
    </form>
  )
}

// --- Rows --------------------------------------------------------------------------------------

/** One tier, rule or group of settings: what it says now, and its fields only while it is edited. */
function EditRow({
  name,
  main,
  changed,
  startOpen = false,
  children,
}: {
  /** What is edited, for a screen reader. */
  name: string
  main: ReactNode
  /** It differs from what is saved: said on the row, since its fields may be closed again. */
  changed: boolean
  /** One made just now is edited right away. */
  startOpen?: boolean
  /** The fields; none for a part that is edited as text. */
  children?: ReactNode
}) {
  const [open, setOpen] = useState(startOpen)
  const id = useId()
  return (
    <li className="row">
      <div className="policy-row">
        <div className="policy-row-main">{main}</div>
        {changed && <span className="flag">changed</span>}
        {children && (
          <button
            type="button"
            className="ghost"
            aria-expanded={open}
            aria-controls={open ? id : undefined}
            aria-label={open ? `Close the fields of ${name}` : `Edit ${name}`}
            onClick={() => setOpen(!open)}
          >
            {open ? 'Close' : 'Edit'}
          </button>
        )}
      </div>
      {open && children && (
        <div id={id} className="policy-fields">
          {children}
        </div>
      )}
    </li>
  )
}

const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b)

// --- Tiers -------------------------------------------------------------------------------------

function Tiers({
  d,
  initial,
  limit,
  offline,
  encryptionOff,
  onChange,
  onText,
}: {
  d: PolicyDraft
  initial: PolicyDraft
  limit?: string
  /** Offline access is on. */
  offline: boolean
  /** The main switch is off, so that a tick encrypts nothing yet. */
  encryptionOff: boolean
  onChange: (tiers: TierView[]) => void
  onText: () => void
}) {
  const last = d.tiers.length - 1

  function set(i: number, change: Partial<TierView>) {
    const next = { ...d.tiers[i], ...change }
    // With no redacted text left, there is nothing to ask for in clear.
    if (('local' in change || 'cloud' in change) && !redacts(next)) next.reveal = false
    onChange(d.tiers.map((t, j) => (j === i ? next : t)))
  }

  return (
    <section className="panel" aria-labelledby="policy-tiers">
      <h2 id="policy-tiers">Tiers</h2>
      {limit && <AsText part="tiers" reason={limit} onText={onText} />}
      <ul className="fold-list">
        {d.tiers.map((t, i) => {
          const id = `tier-${t.id}`
          return (
            <EditRow
              key={t.id}
              name={t.name}
              changed={!same(t, initial.tiers.find((one) => one.id === t.id))}
              main={
                <div className="policy-tier">
                  <span className="policy-tier-name">
                    <TierBadge tier={t.id} compact />
                    <strong>{t.name}</strong>
                  </span>
                  {i === last ? (
                    <span className="policy-tier-never">AI clients never get these documents</span>
                  ) : (
                    <>
                      <Fact label="Local clients">{releaseWords(t.local)}</Fact>
                      <Fact label="Cloud clients">{releaseWords(t.cloud)}</Fact>
                    </>
                  )}
                  <span className="policy-tier-more muted">{tierExtras(t, offline, encryptionOff)}</span>
                </div>
              }
            >
              {!limit && (
                <>
                  {i !== last && (
                    <div className="policy-grid">
                      <label htmlFor={`${id}-name`}>
                        Name
                        <input id={`${id}-name`} value={t.name} onChange={(e) => set(i, { name: e.target.value })} />
                      </label>
                      <label htmlFor={`${id}-local`}>
                        Local clients get
                        <ReleaseSelect id={`${id}-local`} value={t.local} onChange={(local) => set(i, { local })} />
                      </label>
                      <label htmlFor={`${id}-cloud`}>
                        Cloud clients get
                        <ReleaseSelect id={`${id}-cloud`} value={t.cloud} onChange={(cloud) => set(i, { cloud })} />
                      </label>
                    </div>
                  )}
                  <div className="policy-checks">
                    {i !== last && (redacts(t) || t.reveal) && (
                      <label className="check">
                        <input type="checkbox" checked={t.reveal ?? false} onChange={(e) => set(i, { reveal: e.target.checked })} />
                        Clients may ask for single values
                      </label>
                    )}
                    <label className="check">
                      <input type="checkbox" checked={t.encryption ?? false} onChange={(e) => set(i, { encryption: e.target.checked })} />
                      Encrypt
                      {encryptionOff && <Link to="/encryption">Encryption is off</Link>}
                    </label>
                    {offline && (
                      <label className="check">
                        <input type="checkbox" checked={t.offline ?? false} onChange={(e) => set(i, { offline: e.target.checked })} />
                        Offline access
                      </label>
                    )}
                  </div>
                </>
              )}
            </EditRow>
          )
        })}
      </ul>
    </section>
  )
}

/** A value under its name. */
function Fact({ label, children }: { label: string; children: ReactNode }) {
  return (
    <span className="policy-fact">
      <span className="muted">{label}</span>
      {children}
    </span>
  )
}

function ReleaseSelect({ id, value, onChange }: { id: string; value: string; onChange: (value: string) => void }) {
  return (
    <select id={id} value={value} onChange={(e) => onChange(e.target.value)}>
      {RELEASES.map((r) => (
        <option key={r} value={r}>
          {releaseWords(r)}
        </option>
      ))}
      {!RELEASES.includes(value) && <option value={value}>{value}</option>}
    </select>
  )
}

/** A part of the file the form cannot write back: what it is, and the way to the text editor. */
function AsText({ part, reason, onText }: { part: string; reason: string; onText: () => void }) {
  return (
    <Notice kind="info">
      <span>
        The {part} are written in a way this form cannot keep ({reason}), so they are edited as text.{' '}
        <button type="button" className="link" onClick={onText}>
          Edit policies.yaml as text
        </button>
      </span>
    </Notice>
  )
}

// --- Rules -------------------------------------------------------------------------------------

function Rules({
  d,
  initial,
  p,
  limit,
  onChange,
  onText,
}: {
  d: PolicyDraft
  initial: PolicyDraft
  p: PoliciesAnswer
  limit?: string
  onChange: (rules: RuleDraft[]) => void
  onText: () => void
}) {
  const [added, setAdded] = useState<number | null>(null)

  function set(i: number, change: Partial<RuleDraft>) {
    onChange(d.rules.map((r, j) => (j === i ? { ...r, ...change } : r)))
  }

  function add() {
    const rule = emptyRule()
    setAdded(rule.key)
    onChange([...d.rules, rule])
  }

  return (
    <section className="panel" aria-labelledby="policy-rules">
      <div className="section-head">
        <h2 id="policy-rules">Rules</h2>
        {!limit && (
          <button type="button" className="ghost" onClick={add}>
            <Icon name="plus" size={18} /> Add a rule
          </button>
        )}
      </div>
      {limit ? (
        <>
          <AsText part="rules" reason={limit} onText={onText} />
          <ul className="policy-rules-read">
            {p.rules.map((r) => (
              <li key={r.name}>
                <b>{r.name}</b> <span className="muted">{r.match}</span> {r.tier && <TierBadge tier={r.tier} />}{' '}
                {r.holdYears ? <span className="muted">kept for {count(r.holdYears, 'year')}</span> : null}
              </li>
            ))}
          </ul>
        </>
      ) : (
        <>
          {d.rules.length === 0 && <p className="muted">No rules yet.</p>}
          <ul className="fold-list">
            {d.rules.map((r, i) => (
              <EditRow
                key={r.key}
                name={r.name || 'the new rule'}
                startOpen={r.key === added}
                changed={!same(r, initial.rules.find((one) => one.key === r.key))}
                main={<RuleLine r={r} tiers={d.tiers} />}
              >
                <RuleFields
                  r={r}
                  tiers={d.tiers}
                  autoFocus={r.key === added}
                  onChange={(change) => set(i, change)}
                  onRemove={() => onChange(d.rules.filter((_, j) => j !== i))}
                />
              </EditRow>
            ))}
          </ul>
          {(p.rulesComments ?? 0) > 0 && !same(d.rules, initial.rules) && (
            <p className="muted">
              Saving writes the rules anew in {p.path.split('/').pop()}: the {count(p.rulesComments ?? 0, 'comment')} among them go.
            </p>
          )}
        </>
      )}
    </section>
  )
}

/** A rule in one line: its name, what it applies to, and what it does. */
function RuleLine({ r, tiers }: { r: RuleDraft; tiers: TierView[] }) {
  const tier = tiers.find((t) => t.id === r.tier)
  return (
    <div className="policy-rule">
      <div>
        <strong>{r.name || 'New rule'}</strong>
        <div className="muted">{ruleApplies(r)}</div>
      </div>
      <span>
        {r.tier !== '' && (
          <>
            <span className="muted">At least</span> <TierBadge tier={r.tier} /> {tier && tier.name !== tierName(r.tier) && tier.name}
          </>
        )}
      </span>
      <span className="muted">{r.holdYears !== '' && `Kept for ${count(Number(r.holdYears), 'year')}`}</span>
    </div>
  )
}

function RuleFields({
  r,
  tiers,
  autoFocus,
  onChange,
  onRemove,
}: {
  r: RuleDraft
  tiers: TierView[]
  autoFocus: boolean
  onChange: (change: Partial<RuleDraft>) => void
  onRemove: () => void
}) {
  const id = `rule-${r.key}`
  const conditions: ['tags' | 'types' | 'correspondents' | 'paths', string][] = [
    ['tags', 'Tags'],
    ['types', 'Type'],
    ['correspondents', 'Correspondent'],
    ['paths', 'Path'],
  ]
  return (
    <>
      <div className="policy-grid">
        <label htmlFor={`${id}-name`}>
          Name
          <input
            id={`${id}-name`}
            placeholder="Such as Tax papers"
            autoFocus={autoFocus}
            value={r.name}
            onChange={(e) => onChange({ name: e.target.value })}
          />
        </label>
        <label htmlFor={`${id}-tier`}>
          At least
          <select id={`${id}-tier`} value={r.tier} onChange={(e) => onChange({ tier: e.target.value })}>
            <option value="">No tier change</option>
            {tiers.map((t) => (
              <option key={t.id} value={t.id}>
                {t.name}
              </option>
            ))}
            {r.tier !== '' && !tiers.some((t) => t.id === r.tier) && <option value={r.tier}>{r.tier}</option>}
          </select>
        </label>
        <label htmlFor={`${id}-years`} title="Counted from the document’s date. Until then it cannot be deleted.">
          Keep for
          <span className="policy-years">
            <input
              id={`${id}-years`}
              type="number"
              min={1}
              max={100}
              inputMode="numeric"
              value={r.holdYears}
              placeholder="—"
              onChange={(e) => onChange({ holdYears: e.target.value })}
            />
            years
          </span>
        </label>
      </div>
      <fieldset className="settings-group">
        <legend>Applies to</legend>
        <div className="policy-grid four">
          {conditions.map(([key, label]) => (
            <label key={key} htmlFor={`${id}-${key}`}>
              {label}
              <input id={`${id}-${key}`} value={r[key]} onChange={(e) => onChange({ [key]: e.target.value })} />
            </label>
          ))}
        </div>
      </fieldset>
      <div className="policy-fields-foot">
        <span className="muted">
          Separate values with commas. In tags and paths, <code>*</code> stands for any text.{' '}
          <DocsLink to={GUIDE.rules}>How rules work</DocsLink>
        </span>
        <ConfirmButton label="Remove" title={r.name ? `Remove the rule ${r.name}?` : 'Remove this rule?'} confirm="Remove the rule" className="ghost" onConfirm={onRemove}>
          <p>The rule is removed when you save the policies.</p>
        </ConfirmButton>
      </div>
    </>
  )
}

// --- Settings ----------------------------------------------------------------------------------

function Settings({ d, initial, onChange }: { d: PolicyDraft; initial: PolicyDraft; onChange: (settings: PolicySettings) => void }) {
  const s = d.settings
  const set = (change: Partial<PolicySettings>) => onChange({ ...s, ...change })
  const differs = (...keys: (keyof PolicySettings)[]) => keys.some((k) => s[k] !== initial.settings[k])
  const says = settingLines(s, d.tiers)
  return (
    <section className="panel" aria-labelledby="policy-settings">
      <h2 id="policy-settings">Settings</h2>
      <ul className="fold-list">
        <EditRow
          name="Defaults"
          changed={differs('defaultTier', 'trashRetentionDays')}
          main={
            <>
              <strong>Defaults</strong>
              <div className="muted">{says.defaults}</div>
            </>
          }
        >
          <div className="settings-fields">
            <Field id="policy-default-tier" label="Default tier" help={HELP.defaultTier[0]} yaml={HELP.defaultTier[1]}>
              <select id="policy-default-tier" value={s.defaultTier} onChange={(e) => set({ defaultTier: e.target.value })}>
                {d.tiers.map((t) => (
                  <option key={t.id} value={t.id}>
                    {t.name}
                  </option>
                ))}
              </select>
            </Field>
            <Field id="policy-trash-days" label="Days in the trash" help={HELP.trash[0]} yaml={HELP.trash[1]}>
              <input
                id="policy-trash-days"
                type="number"
                min={1}
                value={s.trashRetentionDays}
                onChange={(e) => set({ trashRetentionDays: Number(e.target.value) })}
              />
            </Field>
          </div>
        </EditRow>
        <EditRow
          name="Documents that wait for your approval"
          changed={differs('askSearch', 'askSearchMetadata')}
          main={
            <>
              <strong>Documents that wait for your approval</strong>
              <div className="muted">{says.waiting}</div>
            </>
          }
        >
          <div className="settings-fields">
            <Field id="policy-ask-search" label="A client’s search finds them" help={HELP.askSearch[0]} yaml={HELP.askSearch[1]}>
              <select id="policy-ask-search" value={s.askSearch} onChange={(e) => set({ askSearch: e.target.value })}>
                <option value="text">By their text</option>
                <option value="none">Not at all</option>
              </select>
            </Field>
            <Field id="policy-ask-metadata" label="A client sees of them" help={HELP.askMetadata[0]} yaml={HELP.askMetadata[1]}>
              <select id="policy-ask-metadata" value={s.askSearchMetadata} onChange={(e) => set({ askSearchMetadata: e.target.value })}>
                <option value="minimal">Id, type, date and folder</option>
                <option value="title">Those and the title</option>
                <option value="full">All their metadata</option>
              </select>
            </Field>
          </div>
        </EditRow>
        <EditRow
          name="Limits per client and hour"
          changed={differs('bulkBrakeDocuments', 'bulkBrakeKilobytes', 'bulkBrakeReveals')}
          main={
            <>
              <strong>Limits per client and hour</strong>
              <div className="muted">{says.limits}</div>
            </>
          }
        >
          <div className="settings-fields">
            <Field id="policy-brake-docs" label="Documents" help={HELP.documents[0]} yaml={HELP.documents[1]}>
              <input
                id="policy-brake-docs"
                type="number"
                min={1}
                value={s.bulkBrakeDocuments}
                onChange={(e) => set({ bulkBrakeDocuments: Number(e.target.value) })}
              />
            </Field>
            <Field id="policy-brake-kb" label="Kilobytes of text" help={HELP.kilobytes[0]} yaml={HELP.kilobytes[1]}>
              <input
                id="policy-brake-kb"
                type="number"
                min={1}
                value={s.bulkBrakeKilobytes}
                onChange={(e) => set({ bulkBrakeKilobytes: Number(e.target.value) })}
              />
            </Field>
            <Field id="policy-brake-reveals" label="Requests for single values" help={HELP.reveals[0]} yaml={HELP.reveals[1]}>
              <input
                id="policy-brake-reveals"
                type="number"
                min={0}
                value={s.bulkBrakeReveals}
                onChange={(e) => set({ bulkBrakeReveals: Number(e.target.value) })}
              />
            </Field>
          </div>
        </EditRow>
        <EditRow
          name="Search"
          changed={differs('searchModel')}
          main={
            <>
              <strong>Search</strong>
              <div className="muted">{says.search}</div>
            </>
          }
        >
          <div className="settings-fields">
            <Field id="policy-search-model" label="Search model" help={HELP.searchModel[0]} yaml={HELP.searchModel[1]}>
              <select id="policy-search-model" value={s.searchModel ?? 'idle'} onChange={(e) => set({ searchModel: e.target.value })}>
                <option value="idle">Unloaded when idle</option>
                <option value="keep">Always loaded</option>
              </select>
            </Field>
          </div>
        </EditRow>
      </ul>
      <p className="muted">
        <DocsLink to={GUIDE.policySettings}>What these settings do</DocsLink>
      </p>
    </section>
  )
}

/** Each setting's help, and its key in policies.yaml. */
const HELP = {
  defaultTier: ['For documents in folders without their own tier.', 'default_tier'],
  trash: ['After this time, chiro deletes a document for good. A folder can have its own setting.', 'trash.retention_days'],
  askSearch: ['If you allow this, a match can tell a client a little about the content, but it never shows the text.', 'ask_search'],
  askMetadata: ['In lists and search results, before you approve.', 'ask_search_metadata'],
  documents: ['If a client reads more than this, you have to approve the next documents, even Open ones.', 'bulk_brake.documents'],
  kilobytes: ['The same limit, counted by the amount of text.', 'bulk_brake.kilobytes'],
  reveals: ['How often a client can ask for a replaced value, such as an IBAN. 0 turns it off.', 'bulk_brake.reveals'],
  searchModel: [
    'Always loaded makes the first search faster, but takes about 1 GB of memory all the time.',
    'search_model',
  ],
} as const satisfies Record<string, readonly [string, string]>

/** One setting: its label and its control. Its help and its key in policies.yaml are one click away. */
function Field({ id, label, help, yaml, children }: { id: string; label: string; help: string; yaml: string; children: ReactNode }) {
  return (
    <div className="setting-field" title={`${help} (policies.yaml: ${yaml})`}>
      <label htmlFor={id}>{label}</label>
      {children}
    </div>
  )
}

// --- The file as text --------------------------------------------------------------------------

function TextEditor({
  p,
  open,
  onToggle,
  onSaved,
  ref,
}: {
  p: PoliciesAnswer
  open: boolean
  onToggle: () => void
  onSaved: (message: string) => void
  ref: Ref<HTMLDetailsElement>
}) {
  const [text, setText] = useState(p.text)
  const [impact, setImpact] = useState<TierImpact | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [checking, run] = useFlight()

  async function check() {
    setError(null)
    await run(async () => {
      try {
        setImpact(await api.post<TierImpact>('/api/policies/check', { sha256: p.sha256, text }))
      } catch (e) {
        setError(message(e))
      }
    })
  }

  async function save() {
    setError(null)
    try {
      const done = await api.put<Done>('/api/policies', { sha256: p.sha256, text, confirm: true })
      onSaved(done.message ?? 'Saved.')
    } catch (e) {
      setError(message(e))
    }
  }

  const gives = (impact?.releases ?? []).some((r) => r.looser)
  return (
    <details
      className="panel policy-text"
      ref={ref}
      open={open}
      onToggle={(e) => {
        if (e.currentTarget.open !== open) onToggle()
      }}
    >
      <summary>Edit policies.yaml as text</summary>
      {open && (
        <>
          <p className="muted">
            Unsaved changes from the form are not included.
          </p>
          <textarea
            rows={24}
            spellCheck={false}
            aria-label="policies.yaml"
            value={text}
            onChange={(e) => {
              setText(e.target.value)
              setImpact(null)
            }}
          />
          {error && <ErrorBox error={error} onClose={() => setError(null)} />}
          {impact && <Impact impact={impact} />}
          <ActionBar>
            <button type="button" onClick={() => setText(p.text)}>
              Discard changes
            </button>
            <button type="button" className={impact && impact.errors.length === 0 ? undefined : 'primary'} onClick={() => void check()} disabled={checking || text === p.text}>
              Review changes
            </button>
            {impact && impact.errors.length === 0 && (
              <ConfirmButton
                label="Save"
                title="Save policies.yaml?"
                confirm={
                  impact.looser > 0
                    ? `Save, loosening ${count(impact.looser, 'document')}`
                    : gives
                      ? 'Save, giving clients more'
                      : (impact.revealOn ?? []).length > 0
                        ? 'Save, allowing single values'
                        : 'Save it'
                }
                className="primary"
                onConfirm={() => save()}
              >
                <p>The check above shows what changes for your documents.</p>
              </ConfirmButton>
            )}
          </ActionBar>
        </>
      )}
    </details>
  )
}

// --- What a change does ------------------------------------------------------------------------

/**
 * What a change of policies or of a folder's settings does, in plain words: what tiers give
 * clients now, single values newly allowed, and the documents whose tier changes.
 */
export function Impact({ impact, tiers }: { impact: TierImpact; tiers?: TierView[] }) {
  if (impact.errors.length > 0) {
    return (
      <Notice kind="error">
        <div>
          <strong>This cannot be saved yet:</strong>
          <ul className="impact-list">
            {impact.errors.map((e, i) => (
              <li key={i}>{e}</li>
            ))}
          </ul>
        </div>
      </Notice>
    )
  }
  const name = (id: string) => tiers?.find((t) => t.id === id)?.name ?? tierName(id)
  const releases = impact.releases ?? []
  const reveal = impact.revealOn ?? []
  const encryption = impact.encryption ?? []
  const offline = impact.offline ?? []
  const entries = Object.entries(impact.changes)
  const more = impact.looser > 0 || reveal.length > 0 || releases.some((r) => r.looser)
  const quiet = entries.length === 0 && releases.length === 0 && reveal.length === 0 && encryption.length === 0 && offline.length === 0
  return (
    <Notice kind={more || encryption.some((c) => c.asks) ? 'warn' : quiet ? 'ok' : 'info'}>
      {more && <strong>This gives clients more than before.</strong>}
      <ul className="impact-list">
        {releases.map((r) => (
          <li key={`${r.tier}-${r.client}`}>
            {name(r.tier)}: {r.client} clients get <b>{releaseWords(r.after)}</b> instead of {releaseWords(r.before).toLowerCase()}.
          </li>
        ))}
        {reveal.map((id) => (
          <li key={`reveal-${id}`}>
            {name(id)}: clients can ask you to show a replaced value, such as an IBAN.
          </li>
        ))}
        {encryption.map((c) => (
          <li key={`encryption-${c.tier}`}>
            {c.allowed ? (
              <>
                {name(c.tier)}: {c.on ? 'new documents are encrypted' : 'its documents can be encrypted once you turn encryption on'}.{' '}
                {c.on && c.documents > 0 && `After saving, you get a plan that encrypts ${count(c.documents, 'document')}. `}
                {c.hides &&
                  'AI clients can’t see encrypted documents at all, and you can’t search their text anymore.'}
              </>
            ) : (
              <>
                {name(c.tier)}: {c.on ? 'new documents are no longer encrypted' : 'its documents are not encrypted when you turn encryption on'}.{' '}
                {c.on && c.documents > 0 && `${count(c.documents, 'document')} stay encrypted until you apply the plan that decrypts them.`}
              </>
            )}
          </li>
        ))}
        {offline.map((c) => (
          <li key={`offline-${c.tier}`}>
            {name(c.tier)}:{' '}
            {c.allowed
              ? 'devices can store these documents. A device already set up adds them after you save the selection there.'
              : 'no longer allowed offline. Devices remove these documents at the next sync.'}
          </li>
        ))}
        {impact.looser > 0 && (
          <li>
            {count(impact.looser, 'document')} {impact.looser === 1 ? 'gets' : 'get'} a looser tier.
          </li>
        )}
        {impact.tighter > 0 && (
          <li>
            {count(impact.tighter, 'document')} {impact.tighter === 1 ? 'gets' : 'get'} a stricter tier.
          </li>
        )}
        {entries.map(([change, n]) => (
          <li key={change} className="impact-move">
            {change.split(' → ').map(name).join(' → ')}: {count(n, 'document')}
          </li>
        ))}
        {entries.length === 0 && <li>No filed document changes its tier.</li>}
      </ul>
    </Notice>
  )
}

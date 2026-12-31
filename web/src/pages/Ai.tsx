import { useState } from 'react'
import { api, message } from '../api.ts'
import { tokenCount } from '../chat.ts'
import { GUIDE } from '../docs.ts'
import { count } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { KeyField, StoreNotice } from '../keys.tsx'
import type { AiView, Done, ProviderCheck, ProviderView, StoreView } from '../types.ts'
import { ActionBar, ConfirmButton, ErrorBox, Loading, Notice, PageHeader } from '../ui.tsx'
import { budgetField, estimate, parseBudget, parsePrice, priceField, share } from '../usage.ts'

/** A name as an id: small letters, digits and single dashes, a letter first. */
function slug(name: string) {
  return name
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^[^a-z]+|-+$/g, '')
    .slice(0, 32)
    .replace(/-+$/, '')
}

/** The AI providers chiro calls itself: where each is, how far it is trusted, and whether its key is set. */
export default function Ai() {
  const ai = useLoad(() => api.get<AiView>('/api/ai'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const [open, setOpen] = useState<string | null>(null)
  const [adding, setAdding] = useState(false)

  return (
    <>
      <PageHeader
        title="AI providers"
        docs={GUIDE.providers}
      >
        {!adding && ai.data?.editable && (
          <button type="button" className="primary" onClick={() => setAdding(true)}>
            <Icon name="plus" size={16} />
            Add a provider
          </button>
        )}
      </PageHeader>
      {notice && <Notice kind="ok" onClose={() => setNotice(null)}>{notice}</Notice>}
      {adding && (
        <AddProvider
          taken={ai.data?.providers.map((p) => p.id) ?? []}
          onAdded={(msg) => {
            setAdding(false)
            setNotice(msg)
            ai.reload()
          }}
          onCancel={() => setAdding(false)}
        />
      )}
      {ai.error && <ErrorBox error={ai.error} onRetry={ai.reload} />}
      {!ai.data && !ai.error && <Loading />}
      <StoreNotice store={ai.data?.store} />
      {ai.data && (
        <table className="list phone-cards providers">
          <thead>
            <tr>
              <th>Provider</th>
              <th>What it gets</th>
              <th>Used by</th>
              <th>This month</th>
              <th aria-label="Actions" />
            </tr>
          </thead>
          <tbody>
            {ai.data.providers.map((p) => (
              <ProviderRows
                key={p.id}
                p={p}
                store={ai.data?.store}
                open={open === p.id}
                onToggle={() => setOpen(open === p.id ? null : p.id)}
                onChanged={(msg) => {
                  setNotice(msg)
                  ai.reload()
                }}
              />
            ))}
          </tbody>
        </table>
      )}
    </>
  )
}

/** Whether a provider is expected to have a key: Anthropic's API and any cloud service; a local model rarely asks. */
function keyExpected(p: ProviderView): boolean {
  return p.needsKey || p.trust !== 'local'
}

/** Whether chiro can call a provider now: the dot's colour, and the words. */
function stateOf(p: ProviderView): { dot: string; words: string } {
  if (keyMissing(p)) return { dot: 'dot-warn', words: 'Key missing' }
  if (p.unusable) return { dot: 'dot-bad', words: 'Can’t be used' }
  if (p.exhausted) return { dot: 'dot-warn', words: 'Budget used up' }
  return { dot: 'dot-ok', words: 'Ready' }
}

function keyMissing(p: ProviderView): boolean {
  return p.key.problem != null || (!p.key.source && keyExpected(p))
}

/** One provider: a row with what matters, and under it what is wrong and the open form. */
function ProviderRows({
  p,
  store,
  open,
  onToggle,
  onChanged,
}: {
  p: ProviderView
  store?: StoreView | null
  open: boolean
  onToggle: () => void
  onChanged: (message: string) => void
}) {
  const [name, setName] = useState(p.name)
  const [baseUrl, setBaseUrl] = useState(p.baseUrl ?? '')
  const [trust, setTrust] = useState<string>(p.trust)
  // The month's budget, in million tokens, and the prices: text until it is saved.
  const [budget, setBudget] = useState(budgetField(p.budgetTokens))
  const [inputPrice, setInputPrice] = useState(priceField(p.inputPrice))
  const [outputPrice, setOutputPrice] = useState(priceField(p.outputPrice))
  const [error, setError] = useState<string | null>(null)
  const [check, setCheck] = useState<ProviderCheck | null>(null)
  const [busy, run] = useFlight()
  const changed = !p.builtIn && (name !== p.name || baseUrl !== (p.baseUrl ?? '') || trust !== p.trust)
  const limits = { budgetTokens: parseBudget(budget), inputPrice: parsePrice(inputPrice), outputPrice: parsePrice(outputPrice) }
  const limitsValid = limits.budgetTokens !== undefined && limits.inputPrice !== undefined && limits.outputPrice !== undefined
  const limitsChanged =
    limits.budgetTokens !== (p.budgetTokens ?? null) ||
    limits.inputPrice !== (p.inputPrice ?? null) ||
    limits.outputPrice !== (p.outputPrice ?? null)
  const savable = (changed || limitsChanged) && limitsValid && name.trim() !== ''
  const used = p.inputTokens + p.outputTokens
  const state = stateOf(p)
  const below = open || p.exhausted != null || p.warnings.length > 0

  async function post(path: string, body: unknown) {
    setError(null)
    await run(async () => {
      try {
        const done = await api.post<Done>(path, body)
        onChanged(done.message ?? 'Saved.')
      } catch (e) {
        setError(message(e))
      }
    })
  }

  /** Saves what changed: the provider itself, then its budget and prices, which every provider has. */
  async function save(confirm = false) {
    setError(null)
    await run(async () => {
      try {
        const said: string[] = []
        if (changed) {
          const done = await api.post<Done>(`/api/ai/providers/${p.id}`, { name, baseUrl, trust, ...(confirm ? { confirm } : {}) })
          said.push(done.message ?? 'Saved.')
        }
        if (limitsChanged) {
          const done = await api.post<Done>(`/api/ai/providers/${p.id}/budget`, limits)
          said.push(done.message ?? 'Saved.')
        }
        onChanged(said.join(' ') || 'Saved.')
      } catch (e) {
        setError(message(e))
      }
    })
  }

  async function runCheck() {
    setError(null)
    setCheck(null)
    await run(async () => {
      try {
        setCheck(await api.post<ProviderCheck>(`/api/ai/providers/${p.id}/check`, {}))
      } catch (e) {
        setError(message(e))
      }
    })
  }

  return (
    <>
      <tr className={below ? 'with-more' : undefined}>
        <td>
          <strong>{p.name}</strong>
          <div className="muted provider-state">
            <i className={`dot ${state.dot}`} aria-hidden="true" />
            {state.words}
          </div>
        </td>
        <td data-label="Gets">
          <div>
            <span className="provider-trust">
              <Icon name={p.trust === 'local' ? 'computer' : 'cloud'} size={16} /> {p.trust === 'local' ? 'Local' : 'Cloud'}
            </span>
            <div className="muted">{p.trust === 'local' ? 'Full text' : 'Personal data is replaced'}</div>
          </div>
        </td>
        <td data-label="Used by">
          <div>{p.usedBy.length > 0 ? p.usedBy.map((u) => <div key={u}>{u}</div>) : <span className="muted">Nothing yet</span>}</div>
        </td>
        <td data-label="This month">
          <div>
            {p.calls === 0 && p.budgetTokens == null ? (
              <span className="muted">Nothing</span>
            ) : (
              <>
                {tokenCount(used)} {p.budgetTokens ? `of ${tokenCount(p.budgetTokens)} tokens` : 'tokens'}
                <div className="muted">
                  {count(p.calls, 'call')}
                  {p.budgetTokens == null && ', no budget'}
                  {typeof p.cost === 'number' && p.calls > 0 && (
                    <span title="From the prices you entered. What the provider bills may differ."> · {estimate(p.cost)}</span>
                  )}
                </div>
              </>
            )}
            {p.budgetTokens != null && (
              <div
                className={`progress provider-budget${p.exhausted ? ' spent' : ''}`}
                role="progressbar"
                aria-label={`This month’s tokens of ${p.name} against its budget`}
                aria-valuenow={share(used, p.budgetTokens)}
                aria-valuemin={0}
                aria-valuemax={100}
              >
                <span style={{ width: `${share(used, p.budgetTokens)}%` }} />
              </div>
            )}
          </div>
        </td>
        <td className="actions">
          <button type="button" className={keyMissing(p) && !open ? undefined : 'ghost'} onClick={onToggle} aria-expanded={open}>
            {open ? 'Close' : keyMissing(p) ? 'Add key…' : 'Manage'}
          </button>
        </td>
      </tr>
      {below && (
        <tr className="more">
          <td colSpan={5}>
      {p.exhausted && <Notice kind="warn">{p.exhausted}</Notice>}
      {p.warnings.map((w) => (
        <Notice key={w} kind="warn">
          {w}
        </Notice>
      ))}
      {open && (
        <div className="surface client-body">
          <p className="muted provider-api">
            {p.type === 'anthropic' ? 'Anthropic API' : 'OpenAI-compatible API'}
            {p.baseUrl && (
              <>
                {' '}
                at <code>{p.baseUrl}</code>
              </>
            )}
          </p>
          {p.unusable && <Notice kind="warn">{p.unusable}</Notice>}
          <KeyField
            secret={p.key}
            store={store}
            label="Key"
            help={
              keyExpected(p)
                ? undefined
                : 'Only needed if the server asks for one.'
            }
            onChanged={onChanged}
          />
          {!p.builtIn && (
            <div className="form-grid hinted">
              <label>
                Name
                <input value={name} onChange={(e) => setName(e.target.value)} maxLength={80} />
              </label>
              <label>
                Address
                <input
                  value={baseUrl}
                  onChange={(e) => setBaseUrl(e.target.value)}
                  spellCheck={false}
                  inputMode="url"
                  placeholder="https://openrouter.ai/api/v1"
                />
                <span className="setting-help">Including the version, for example /v1.</span>
              </label>
              <label>
                Trust
                <select value={trust} onChange={(e) => setTrust(e.target.value)}>
                  <option value="cloud">Cloud: personal data is replaced</option>
                  <option value="local">Local: gets the full text</option>
                </select>
                <span className="setting-help">Choose Local only for a model on your own machines.</span>
              </label>
            </div>
          )}
          <div className="form-grid hinted">
            <label>
              Monthly budget
              <input
                value={budget}
                onChange={(e) => setBudget(e.target.value)}
                inputMode="decimal"
                placeholder="No limit"
                aria-invalid={limits.budgetTokens === undefined}
              />
              <span className="setting-help">
                Million tokens. When they are used up, chiro stops using this provider until the next month.
              </span>
            </label>
            <label>
              Input price
              <input
                value={inputPrice}
                onChange={(e) => setInputPrice(e.target.value)}
                inputMode="decimal"
                placeholder="None"
                aria-invalid={limits.inputPrice === undefined}
              />
              <span className="setting-help">US dollars per million tokens.</span>
            </label>
            <label>
              Output price
              <input
                value={outputPrice}
                onChange={(e) => setOutputPrice(e.target.value)}
                inputMode="decimal"
                placeholder="None"
                aria-invalid={limits.outputPrice === undefined}
              />
              <span className="setting-help">
                US dollars per million tokens.
              </span>
            </label>
          </div>
          {!limitsValid && (
            <p className="setting-help warn">A budget must be above zero, such as 2 or 0.5. A price can be 0 or more.</p>
          )}
          {check && (
            <Notice kind={check.ok ? 'ok' : 'error'} onClose={() => setCheck(null)}>
              <span>{check.message}</span>
              {check.models.length > 0 && (
                <details className="setup">
                  <summary>Its models</summary>
                  <p className="muted small-print">{check.models.join(', ')}</p>
                </details>
              )}
            </Notice>
          )}
          {error && <ErrorBox error={error} onClose={() => setError(null)} />}
          <ActionBar
            start={
              !p.builtIn && (
                <ConfirmButton
                  label="Remove"
                  title={`Remove ${p.name}?`}
                  confirm="Remove it"
                  onConfirm={() => post(`/api/ai/providers/${p.id}/remove`, {})}
                >
                  <p>
                    The key you saved here is deleted too.
                  </p>
                </ConfirmButton>
              )
            }
          >
            <button type="button" disabled={busy} onClick={() => void runCheck()}>
              Check it answers
            </button>
            {changed && trust === 'local' && p.trust !== 'local' && p.chats.length > 0 ? (
              // Its chats become local with it: they get in clear what a cloud model gets redacted.
              <ConfirmButton
                label="Save"
                title={`Trust ${name.trim() || p.name} as local?`}
                confirm="Yes, it runs on my machines"
                className="primary"
                disabled={busy || !savable}
                onConfirm={() => save(true)}
              >
                <p>
                  {p.chats.join(', ')} will get the full text of documents up to {p.chats.length === 1 ? 'its limit' : 'their limits'},
                  without redaction. Only do this if the model really runs on your own machines.
                </p>
              </ConfirmButton>
            ) : (
              <button type="button" className="primary" disabled={busy || !savable} onClick={() => void save()}>
                Save
              </button>
            )}
          </ActionBar>
        </div>
      )}
          </td>
        </tr>
      )}
    </>
  )
}

function AddProvider({ taken, onAdded, onCancel }: { taken: string[]; onAdded: (message: string) => void; onCancel: () => void }) {
  const [name, setName] = useState('')
  const [id, setId] = useState<string | null>(null)
  const [type, setType] = useState('openai')
  const [baseUrl, setBaseUrl] = useState('')
  const [trust, setTrust] = useState('cloud')
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  // The id follows the name until you write your own.
  const shownId = id ?? slug(name)
  const idTaken = taken.includes(shownId)

  return (
    <section className="surface client-add" aria-labelledby="provider-add-title">
      <h2 id="provider-add-title">Add a provider</h2>
      <form
        onSubmit={(e) => {
          e.preventDefault()
          setError(null)
          void run(async () => {
            try {
              const done = await api.post<Done>('/api/ai/providers', { id: shownId, name, type, baseUrl, trust })
              onAdded(done.message ?? 'Added.')
            } catch (e) {
              setError(message(e))
            }
          })
        }}
      >
        <div className="form-grid hinted">
          <label>
            Name
            <input value={name} onChange={(e) => setName(e.target.value)} placeholder="OpenRouter" maxLength={80} required autoFocus />
          </label>
          <label>
            Id
            <input
              value={shownId}
              onChange={(e) => setId(e.target.value.toLowerCase())}
              spellCheck={false}
              maxLength={32}
              pattern="[a-z][a-z0-9]*(-[a-z0-9]+)*"
              required
            />
            {idTaken && <span className="setting-help warn">A provider with this id exists already.</span>}
          </label>
          <label>
            Kind
            <select value={type} onChange={(e) => setType(e.target.value)}>
              <option value="openai">OpenAI-compatible API</option>
              <option value="anthropic">Anthropic API at another address</option>
            </select>
          </label>
          <label>
            Address
            <input
              value={baseUrl}
              onChange={(e) => setBaseUrl(e.target.value)}
              spellCheck={false}
              inputMode="url"
              placeholder={type === 'openai' ? 'https://openrouter.ai/api/v1' : 'https://gateway.example.com'}
              required
            />
            <span className="setting-help">
              {type === 'openai' ? (
                <>
                  Including the version, for example <code>http://ollama:11434/v1</code>.
                </>
              ) : (
                'Only the address, without a path.'
              )}
            </span>
          </label>
          <label>
            Trust
            <select value={trust} onChange={(e) => setTrust(e.target.value)}>
              <option value="cloud">Cloud: personal data is replaced</option>
              <option value="local">Local: gets the full text</option>
            </select>
            <span className="setting-help">Choose Local only for a model on your own machines.</span>
          </label>
        </div>
        <ActionBar>
          <button type="button" onClick={onCancel}>
            Cancel
          </button>
          <button className="primary" type="submit" disabled={busy || !name.trim() || !shownId || idTaken}>
            Add provider
          </button>
        </ActionBar>
      </form>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
    </section>
  )
}

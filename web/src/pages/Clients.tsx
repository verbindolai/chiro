import { useEffect, useState } from 'react'
import { api, message } from '../api.ts'
import { GUIDE } from '../docs.ts'
import { formatDate, tierName } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { ServiceHow } from '../services.tsx'
import { Activity } from '../activity.tsx'
import { ClientConfigs } from '../clientconfig.tsx'
import { navigate, useLocation } from '../router.ts'
import type { AiView, ClientView, ClientsAnswer, Done, LimitPreview, ProviderCheck, ProviderView } from '../types.ts'
import { Icon } from '../icons.tsx'
import { ActionBar, ConfirmButton, DocsLink, Empty, ErrorBox, Link, Loading, Notice, PageHeader, TierBadge } from '../ui.tsx'

/** The client registry: AI clients with their own token, tier limit, trust and write mode. */
export default function Clients() {
  const clients = useLoad(() => api.get<ClientsAnswer>('/api/clients'), [])
  // The classifier's model runs at one of the server's AI providers.
  const ai = useLoad(() => api.get<AiView>('/api/ai'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const [token, setToken] = useState<{ name: string; token: string } | null>(null)
  const [open, setOpen] = useState<string | null>(null)
  // The Chat page sends here to add a chat (`?add=chat`).
  const { query } = useLocation()
  const [adding, setAdding] = useState<'client' | 'chat' | null>(query.get('add') === 'chat' ? 'chat' : null)
  useEffect(() => {
    if (query.get('add')) navigate('/clients', { replace: true })
  }, [query])

  const revoked = clients.data?.clients.filter((c) => c.revoked) ?? []
  const current = clients.data?.clients.filter((c) => !c.revoked) ?? []
  const rowOf = (c: ClientView) => ({
    c,
    open: open === c.id,
    onToggle: () => setOpen(open === c.id ? null : c.id),
    onChanged: (msg: string) => {
      setNotice(msg)
      clients.reload()
    },
  })

  return (
    <>
      <PageHeader
        title="Clients"
        docs={GUIDE.clients}
      >
        {!adding && (
          <>
            <button type="button" onClick={() => setAdding('chat')}>
              <Icon name="chat" size={16} />
              Add a chat
            </button>
            <button type="button" className="primary" onClick={() => setAdding('client')}>
              <Icon name="plus" size={16} />
              Add a client
            </button>
          </>
        )}
      </PageHeader>
      {clients.data && !clients.data.redacts && (
        <Notice kind="warn">
          <span>Redaction is not set up, so cloud clients only see Open documents.</span>
          <details className="setup">
            <summary>How to turn it on</summary>
            <ServiceHow id="pii" />
          </details>
        </Notice>
      )}
      {notice && <Notice kind="ok" onClose={() => setNotice(null)}>{notice}</Notice>}
      {token && (
        // The same lines as the setup's client step: the address, the header and each client's config.
        <section className="surface client-token" aria-labelledby="client-token-title">
          <h2 id="client-token-title">Connect {token.name}</h2>
          <Notice kind="warn">
            <span>
              <strong>The token is only shown now.</strong>
            </span>
          </Notice>
          <ClientConfigs token={token.token} />
          <ActionBar>
            <button type="button" className="primary" onClick={() => setToken(null)}>
              I have copied it
            </button>
          </ActionBar>
        </section>
      )}
      {adding === 'client' && (
        <AddClient
          onAdded={(name, t) => {
            setAdding(null)
            setToken({ name, token: t })
            clients.reload()
          }}
          onCancel={() => setAdding(null)}
        />
      )}
      {adding === 'chat' && (
        <AddChat
          providers={ai.data?.providers ?? []}
          onAdded={(c) => {
            setAdding(null)
            setNotice(`Added ${c.name}. It can see documents up to ${tierName(c.limit ?? '')}.`)
            clients.reload()
          }}
          onCancel={() => setAdding(null)}
        />
      )}
      {clients.error && <ErrorBox error={clients.error} onRetry={clients.reload} />}
      {!clients.data && !clients.error && <Loading />}
      {clients.data && current.length === 0 && <Empty icon="clients">No clients yet.</Empty>}
      {current.map((c) => (
        <ClientCard key={c.id} {...rowOf(c)} tiers={clients.data!.tiers} providers={ai.data?.providers ?? []} />
      ))}
      {revoked.length > 0 && (
        <details className="clients-revoked">
          <summary>{revoked.length} revoked</summary>
          {revoked.map((c) => (
            <RevokedClient key={c.id} {...rowOf(c)} />
          ))}
        </details>
      )}
    </>
  )
}

/** A client that was revoked: when, what it did, and the way to take it off the list for good. */
function RevokedClient({
  c,
  open,
  onToggle,
  onChanged,
}: {
  c: ClientView
  open: boolean
  onToggle: () => void
  onChanged: (message: string) => void
}) {
  async function remove() {
    try {
      const done = await api.post<Done>(`/api/clients/${c.id}/delete`, {})
      onChanged(done.message ?? 'Deleted.')
    } catch (e) {
      // The dialog shows why.
      return message(e)
    }
  }

  return (
    <article className="row client">
      <header className="plan-head">
        <div>
          <strong>{c.name}</strong> {c.kind && <span className="flag">{c.kind}</span>}
          <div className="muted">
            Revoked {formatDate(c.revoked)}
            {c.created && <> · added {formatDate(c.created)}</>}
          </div>
        </div>
        <button type="button" className="ghost" onClick={onToggle} aria-expanded={open}>
          {open ? 'Close' : 'Manage'}
        </button>
      </header>
      {open && (
        <div className="client-body">
          <ActionBar
            start={
              <ConfirmButton label="Delete" title={`Delete ${c.name}?`} confirm="Delete now" onConfirm={remove}>
                <p>
                  Its activity is no longer shown here, and old plans no longer show its name. The audit log keeps its
                  requests. This can’t be undone.
                </p>
              </ConfirmButton>
            }
          />
          <Activity id={c.id} />
        </div>
      )}
    </article>
  )
}

function ClientCard({
  c,
  tiers,
  providers,
  open,
  onToggle,
  onChanged,
}: {
  c: ClientView
  tiers: string[]
  providers: ProviderView[]
  open: boolean
  onToggle: () => void
  onChanged: (message: string) => void
}) {
  const [error, setError] = useState<string | null>(null)
  const [tier, setTier] = useState(c.limit ?? '')
  const [preview, setPreview] = useState<LimitPreview | null>(null)
  const [busy, run] = useFlight()

  async function act(path: string, body: unknown) {
    setError(null)
    await run(async () => {
      try {
        const done = await api.post<Done>(path, body)
        setPreview(null)
        onChanged(done.message ?? 'Saved.')
      } catch (e) {
        setError(message(e))
      }
    })
  }

  async function previewLimit(next: string) {
    setTier(next)
    setError(null)
    setPreview(null)
    if (next === c.limit) return
    try {
      setPreview(await api.post<LimitPreview>(`/api/clients/${c.id}/limit/preview`, { tier: next }))
    } catch (e) {
      setError(message(e))
    }
  }

  // A chat of the Chat page never connects, yet passes the same gate: its limit and what it may change are set here too.
  const chat = c.kind === 'chat'
  const live = c.connects || chat
  return (
    <article className={`row client ${c.kind === 'classifier' && !c.active ? 'inactive' : ''}`}>
      <header className="plan-head">
        <div>
          <strong>{c.name}</strong> {c.kind && <span className="flag">{c.kind}</span>}
          {c.kind === 'classifier' ? (
            // It never passes the gate: no tier limit, no writes; it sees its classifier view.
            <div className="muted">
              {c.active ? 'On' : 'Off'} · suggests folders for new files in the inbox
              {c.model && <> · {c.model}</>}
              {c.model && c.provider !== 'anthropic' && <> at {c.providerName ?? c.provider}</>}
              {c.created && <> · added {formatDate(c.created)}</>}
            </div>
          ) : (
            <div className="muted">
              <Icon name={c.trust === 'local' ? 'computer' : 'cloud'} size={15} />{' '}
              {chat ? (c.trust === 'local' ? 'Local model' : 'Cloud model') : c.trust === 'local' ? 'Local client' : 'Cloud client'}
              {chat && c.model && (
                <>
                  {' '}
                  · {c.model} at {c.providerName ?? c.provider}
                </>
              )}{' '}
              · sees up to <TierBadge tier={c.limit} />
              {c.tierLimit && c.tierLimit !== c.limit && <> (set to {tierName(c.tierLimit)})</>} ·{' '}
              {c.writeMode === 'none' ? 'changes nothing' : 'proposes changes you approve'}
              {c.addToInbox && <> · adds to the inbox</>}
              {c.created && <> · added {formatDate(c.created)}</>}
            </div>
          )}
        </div>
        <button type="button" className="ghost" onClick={onToggle} aria-expanded={open}>
          {open ? 'Close' : 'Manage'}
        </button>
      </header>
      {open && live && (
        <div className="client-body">
          {chat && c.providerProblem && (
            <Notice kind="warn">
              <span>
                {c.providerProblem} It can’t answer until this is fixed. <Link to="/ai">Open AI providers</Link>
              </span>
            </Notice>
          )}
          <div className="form-grid">
            <label>
              Sees up to
              <select value={tier} onChange={(e) => void previewLimit(e.target.value)}>
                {tiers.map((t) => (
                  <option key={t} value={t} disabled={tiers.indexOf(t) > tiers.indexOf(c.maxLimit ?? '')}>
                    {tierName(t)}
                    {tiers.indexOf(t) > tiers.indexOf(c.maxLimit ?? '') ? ' (needs personal-data detection)' : ''}
                  </option>
                ))}
              </select>
            </label>
            <label>
              May change
              <select
                value={c.writeMode === 'auto' ? 'approve' : c.writeMode}
                onChange={(e) => void act(`/api/clients/${c.id}/writes`, { mode: e.target.value })}
              >
                <option value="none">Nothing</option>
                <option value="approve">Proposes changes; you approve each</option>
              </select>
            </label>
            {!chat && (
              <label>
                May add to the inbox
                <select
                  value={c.addToInbox ? 'yes' : 'no'}
                  onChange={(e) => void act(`/api/clients/${c.id}/inbox`, { on: e.target.value === 'yes' })}
                >
                  <option value="no">No</option>
                  <option value="yes">Yes, up to 20 documents a day</option>
                </select>
              </label>
            )}
          </div>
          {chat && (
            <ModelChoice
              c={c}
              providers={providers}
              busy={busy}
              onSave={(body) => act(`/api/clients/${c.id}/model`, body)}
            />
          )}
          {preview && (
            <Notice kind={preview.raises ? 'warn' : 'info'}>
              <span>
                {preview.raises ? 'Raising' : 'Lowering'} the limit from <TierBadge tier={preview.from} /> to{' '}
                <TierBadge tier={preview.to} />:{' '}
                {Object.keys(preview.documents).length === 0
                  ? 'none of your documents are affected.'
                  : `${preview.raises ? 'it would see' : 'it would no longer see'} ${Object.entries(preview.documents)
                      .map(([t, n]) => `${n} ${tierName(t)}`)
                      .join(', ')} ${Object.values(preview.documents).reduce((a, b) => a + b, 0) === 1 ? 'document' : 'documents'}.`}
              </span>
              <ActionBar>
                <button
                  type="button"
                  onClick={() => {
                    setPreview(null)
                    setTier(c.limit ?? '')
                  }}
                >
                  Cancel
                </button>
                {preview.raises ? (
                  <ConfirmButton
                    label="Raise the limit"
                    title={`Let ${c.name} see up to ${tierName(preview.to)}?`}
                    confirm={`Yes, let it see ${tierName(preview.to)}`}
                    className="primary"
                    onConfirm={() => act(`/api/clients/${c.id}/limit`, { tier, confirm: true })}
                  >
                  </ConfirmButton>
                ) : (
                  <button type="button" className="primary" disabled={busy} onClick={() => void act(`/api/clients/${c.id}/limit`, { tier })}>
                    Lower the limit
                  </button>
                )}
              </ActionBar>
            </Notice>
          )}
          {error && <ErrorBox error={error} onClose={() => setError(null)} />}
          <ActionBar
            start={
              chat ? (
                <ConfirmButton
                  label="Remove this chat"
                  title={`Remove ${c.name}?`}
                  confirm="Remove now"
                  onConfirm={() => act(`/api/clients/${c.id}/revoke`, {})}
                >
                  <p>Its conversations stay until they are deleted.</p>
                </ConfirmButton>
              ) : (
                <ConfirmButton
                  label="Revoke its token"
                  title={`Revoke the token of ${c.name}?`}
                  confirm="Revoke now"
                  onConfirm={() => act(`/api/clients/${c.id}/revoke`, {})}
                >
                  <p>It can’t connect anymore. This can’t be undone.</p>
                </ConfirmButton>
              )
            }
          />
          <Activity id={c.id} />
        </div>
      )}
      {open && !live && (
        <div className="client-body">
          {c.kind === 'classifier' ? (
            <>
              <p className="muted">
                <DocsLink to={GUIDE.providers}>What is sent to the provider</DocsLink>
              </p>
              {!c.apiKey && (
                <Notice kind="warn">
                  {/* One span: a notice lays out each child as its own line. */}
                  <span>
                    {c.providerProblem ?? 'Its provider can’t be reached.'} It doesn’t work until this is fixed.{' '}
                    <Link to="/ai">Open AI providers</Link>
                  </span>
                </Notice>
              )}
              <p className="muted">
                {c.active ? 'On' : 'Off'} · {c.model} at {c.providerName ?? c.provider}
              </p>
              <ModelChoice
                c={c}
                providers={providers}
                busy={busy}
                onSave={(body) => act(`/api/clients/${c.id}/model`, body)}
              />
              <ActionBar>
                {c.active ? (
                  <button type="button" disabled={busy} onClick={() => void act(`/api/clients/${c.id}/active`, { active: false })}>
                    Turn off
                  </button>
                ) : (
                  <ConfirmButton
                    label="Turn on"
                    title={`Turn on ${c.name}?`}
                    confirm={`Yes, use ${c.model ?? 'the model'}`}
                    className="primary"
                    disabled={!c.apiKey}
                    onConfirm={() => act(`/api/clients/${c.id}/active`, { active: true })}
                  >
                    <p>chiro sends your folder names, except Sealed ones, and a short redacted excerpt of each new inbox file to{' '}
                    {c.model ?? 'the model'}.</p>
                  </ConfirmButton>
                )}
              </ActionBar>
              {error && <ErrorBox error={error} onClose={() => setError(null)} />}
            </>
          ) : null}
          <Activity id={c.id} />
        </div>
      )}
    </article>
  )
}

/** The model of the classifier or of a chat, and the provider that runs it. */
function ModelChoice({
  c,
  providers,
  busy,
  onSave,
}: {
  c: ClientView
  providers: ProviderView[]
  busy: boolean
  onSave: (body: { provider: string; model: string }) => Promise<void>
}) {
  const [provider, setProvider] = useState(c.provider ?? 'anthropic')
  const [model, setModel] = useState(c.model ?? '')
  const changed = provider !== (c.provider ?? 'anthropic') || model.trim() !== (c.model ?? '')
  // An entry may name a provider this chiro does not have (any more): it stays choosable, as it is written.
  const known = providers.some((p) => p.id === provider)
  return (
    <form
      onSubmit={(e) => {
        e.preventDefault()
        void onSave({ provider, model: model.trim() })
      }}
    >
      <div className="form-grid hinted">
        <label>
          Provider
          <select value={provider} onChange={(e) => setProvider(e.target.value)}>
            {!known && <option value={provider}>{provider} (not set up)</option>}
            {providers.map((p) => (
              <option key={p.id} value={p.id}>
                {p.name}
              </option>
            ))}
          </select>
        </label>
        <label>
          Model
          <input value={model} onChange={(e) => setModel(e.target.value)} spellCheck={false} maxLength={120} />
        </label>
      </div>
      <ActionBar>
        <button type="submit" disabled={busy || !changed || !model.trim()}>
          Save model
        </button>
      </ActionBar>
    </form>
  )
}

function AddClient({ onAdded, onCancel }: { onAdded: (name: string, token: string) => void; onCancel: () => void }) {
  const [name, setName] = useState('')
  const [trust, setTrust] = useState('cloud')
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  return (
    <section className="surface client-add" aria-labelledby="client-add-title">
      <h2 id="client-add-title">Add a client</h2>
      <p className="muted">
        Local is only for a model on your own machine. Claude Desktop is a cloud client.
      </p>
      <form
        className="client-add-form"
        onSubmit={(e) => {
          e.preventDefault()
          setError(null)
          // One client per press: a second press while the first is on its way would make a second token.
          void run(async () => {
            try {
              const c = await api.post<{ client: ClientView; token: string }>('/api/clients', { name, trust })
              setName('')
              onAdded(c.client.name, c.token)
            } catch (e) {
              setError(message(e))
            }
          })
        }}
      >
        <div className="form-grid hinted">
          <label>
            Name
            <input value={name} onChange={(e) => setName(e.target.value)} placeholder="Claude Desktop" required autoFocus />
          </label>
          <label>
            Where its model runs
            <select value={trust} onChange={(e) => setTrust(e.target.value)}>
              <option value="cloud">Cloud client</option>
              <option value="local">Local client</option>
            </select>
          </label>
        </div>
        <ActionBar>
          <button type="button" onClick={onCancel}>
            Cancel
          </button>
          <button className="primary" type="submit" disabled={busy || !name.trim()}>
            Add and show its token
          </button>
        </ActionBar>
      </form>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
    </section>
  )
}

/** A chat for the Chat page: a name, and the model that answers, at one of the server's AI providers. */
function AddChat({
  providers,
  onAdded,
  onCancel,
}: {
  providers: ProviderView[]
  onAdded: (chat: ClientView) => void
  onCancel: () => void
}) {
  const [name, setName] = useState('')
  const [picked, setPicked] = useState<string | null>(null)
  const [model, setModel] = useState('')
  const [models, setModels] = useState<{ of: string; ids: string[] } | null>(null)
  const [said, setSaid] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  // The first provider that can be called, until you pick one.
  const provider = providers.find((p) => p.id === picked) ?? providers.find((p) => !p.unusable) ?? providers[0] ?? null

  // Asks the provider which models it has: its address answers and its key is taken; no document text is sent.
  async function list() {
    if (!provider) return
    setError(null)
    setSaid(null)
    await run(async () => {
      try {
        const check = await api.post<ProviderCheck>(`/api/ai/providers/${provider.id}/check`, {})
        if (check.ok) setModels({ of: provider.id, ids: check.models })
        setSaid(check.ok ? `${check.message} Pick one in the field, or write its id.` : check.message)
      } catch (e) {
        setError(message(e))
      }
    })
  }

  return (
    <section className="surface chat-add" aria-labelledby="chat-add-title">
      <h2 id="chat-add-title">Add a chat</h2>
      <form
        onSubmit={(e) => {
          e.preventDefault()
          if (!provider) return
          setError(null)
          void run(async () => {
            try {
              onAdded(await api.post<ClientView>('/api/clients/chats', { name, provider: provider.id, model: model.trim() }))
            } catch (e) {
              setError(message(e))
            }
          })
        }}
      >
        <div className="form-grid hinted">
          <label>
            Name
            <input value={name} onChange={(e) => setName(e.target.value)} placeholder="Archive chat" required maxLength={80} autoFocus />
          </label>
          <label>
            Provider
            <select
              value={provider?.id ?? ''}
              onChange={(e) => {
                setPicked(e.target.value)
                setSaid(null)
              }}
            >
              {providers.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.name} ({p.trust})
                </option>
              ))}
            </select>
            {provider?.unusable && (
              <span className="setting-help warn">
                {provider.unusable} The chat can’t answer until this is fixed. <Link to="/ai">Open AI providers</Link>
              </span>
            )}
          </label>
          <label>
            Model
            <input
              value={model}
              onChange={(e) => setModel(e.target.value)}
              list="chat-add-models"
              spellCheck={false}
              required
              maxLength={120}
            />
            <datalist id="chat-add-models">
              {(models?.of === provider?.id ? (models?.ids ?? []) : []).map((id) => (
                <option key={id} value={id} />
              ))}
            </datalist>
            <span className="setting-help">
              The model’s ID at the provider.{' '}
              <button type="button" className="link" disabled={busy || !provider || !!provider.unusable} onClick={() => void list()}>
                List its models
              </button>
            </span>
          </label>
        </div>
        {said && <p className="muted small">{said}</p>}
        {error && <ErrorBox error={error} onClose={() => setError(null)} />}
        <ActionBar>
          <button type="button" onClick={onCancel}>
            Cancel
          </button>
          <button className="primary" type="submit" disabled={busy || !name.trim() || !model.trim() || !provider}>
            Add the chat
          </button>
        </ActionBar>
      </form>
    </section>
  )
}

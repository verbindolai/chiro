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
import { ActionBar, ConfirmButton, Empty, ErrorBox, Link, Loading, Notice, PageHeader, TierBadge } from '../ui.tsx'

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

  return (
    <>
      <PageHeader
        title="Clients"
        description="The AI apps and chats that can read your documents, and how much each one can see."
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
          <span>Redaction is not set up, so cloud clients only see Open documents, whatever their limit is.</span>
          <details className="setup">
            <summary>How to turn it on</summary>
            <ServiceHow id="pii" />
          </details>
        </Notice>
      )}
      {notice && <Notice kind="ok">{notice}</Notice>}
      {token && (
        // The same lines as the setup's client step: the address, the header and each client's config.
        <section className="surface client-token" aria-labelledby="client-token-title">
          <h2 id="client-token-title">Connect {token.name}</h2>
          <Notice kind="warn">
            <span>
              <strong>The token is only shown now.</strong> Copy what your client needs before you leave this page.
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
            setNotice(`Added ${c.name}. It can see documents up to ${tierName(c.limit ?? '')} and propose changes. You can change both under Manage.`)
            clients.reload()
          }}
          onCancel={() => setAdding(null)}
        />
      )}
      {clients.error && <ErrorBox error={clients.error} onRetry={clients.reload} />}
      {!clients.data && !clients.error && <Loading />}
      {clients.data?.clients.length === 0 && <Empty icon="clients">No clients yet.</Empty>}
      {clients.data?.clients.map((c) => (
        <ClientCard
          key={c.id}
          c={c}
          tiers={clients.data!.tiers}
          providers={ai.data?.providers ?? []}
          open={open === c.id}
          onToggle={() => setOpen(open === c.id ? null : c.id)}
          onChanged={(msg) => {
            setNotice(msg)
            clients.reload()
          }}
        />
      ))}
    </>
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
  const live = c.connects || (chat && !c.revoked)
  return (
    <article className={`panel client ${live ? '' : 'inactive'}`}>
      <header className="plan-head">
        <div>
          <strong>{c.name}</strong> {c.kind && <span className="flag">{c.kind}</span>}
          {c.revoked && <span className="flag">revoked {formatDate(c.revoked)}</span>}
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
          {chat && (
            <p className="muted">
              You use this model on the Chat page. It only sees documents up to its limit, like any other client.
            </p>
          )}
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
              <span className="setting-help">
                The highest tier it can see.{c.trust !== 'local' && ' Personal data in Redacted and Ask documents is replaced.'}
              </span>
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
              <span className="setting-help">Its proposals wait in Plans.</span>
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
                <span className="setting-help">What it adds waits in the inbox until you file it.</span>
              </label>
            )}
          </div>
          {chat && (
            <ModelChoice
              c={c}
              providers={providers}
              busy={busy}
              help="At a cloud provider, personal data in Redacted and Ask documents is replaced."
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
                    <p>It can see these documents from its next request on.</p>
                  </ConfirmButton>
                ) : (
                  <button type="button" className="primary" disabled={busy} onClick={() => void act(`/api/clients/${c.id}/limit`, { tier })}>
                    Lower the limit
                  </button>
                )}
              </ActionBar>
            </Notice>
          )}
          {error && <ErrorBox error={error} />}
          <ActionBar
            start={
              chat ? (
                <ConfirmButton
                  label="Remove this chat"
                  title={`Remove ${c.name}?`}
                  confirm="Remove now"
                  onConfirm={() => act(`/api/clients/${c.id}/revoke`, {})}
                >
                  <p>It stops answering. You can still read its conversations until they are deleted.</p>
                </ConfirmButton>
              ) : (
                <ConfirmButton
                  label="Revoke its token"
                  title={`Revoke the token of ${c.name}?`}
                  confirm="Revoke now"
                  onConfirm={() => act(`/api/clients/${c.id}/revoke`, {})}
                >
                  <p>It can’t connect anymore. To use it again, you have to add it as a new client.</p>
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
                It suggests a folder for each new file in the inbox. For this, chiro sends it your folder names, except Sealed ones,
                and the file’s name with about 300 characters of its text. Personal data is replaced first. You can see below what
                was sent.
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
                help="Personal data is always replaced before anything is sent."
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
              {error && <ErrorBox error={error} />}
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
  help,
  onSave,
}: {
  c: ClientView
  providers: ProviderView[]
  busy: boolean
  /** What choosing another provider means for what is sent. */
  help: string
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
          <span className="setting-help">
            One of your <Link to="/ai">AI providers</Link>. {help}
          </span>
        </label>
        <label>
          Model
          <input value={model} onChange={(e) => setModel(e.target.value)} spellCheck={false} maxLength={120} />
          <span className="setting-help">The model’s ID at the provider.</span>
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
        Choose <strong>Local</strong> only if the model runs on your own machine. Apps such as Claude Desktop are cloud clients.
        A new client only sees Open documents until you give it more access.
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
        <div className="client-add-fields">
          <input
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="Claude Desktop"
            required
            aria-label="Name"
            autoFocus
          />
          <select value={trust} onChange={(e) => setTrust(e.target.value)} aria-label="Where its model runs">
            <option value="cloud">Cloud client</option>
            <option value="local">Local client</option>
          </select>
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
      {error && <ErrorBox error={error} />}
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
  const local = provider?.trust === 'local'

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
      <p className="muted">
        Choose a model from one of your <Link to="/ai">AI providers</Link> to use it on the Chat page.
      </p>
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
            <span className={provider?.unusable ? 'setting-help warn' : 'setting-help'}>
              {provider?.unusable
                ? `${provider.unusable} The chat can’t answer until this is fixed.`
                : local
                  ? 'Local: the model gets the full text of documents up to the chat’s limit.'
                  : 'Cloud: personal data in Redacted and Ask documents is replaced before it is sent.'}
            </span>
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
        {error && <ErrorBox error={error} />}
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

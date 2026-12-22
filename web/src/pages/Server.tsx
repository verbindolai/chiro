import { api } from '../api.ts'
import { CONFIGURATION } from '../docs.ts'
import { useLoad } from '../hooks.ts'
import { KeyField, KeySource, StoreNotice } from '../keys.tsx'
import { ServiceList } from '../services.tsx'
import type { ServerView } from '../types.ts'
import { ErrorBox, Link, Loading, Notice, PageHeader } from '../ui.tsx'

/**
 * How this instance is configured, in one place: the services and where each setting comes
 * from, the companions, and the keys and passwords. The settings come from chiro's environment;
 * the keys and passwords may be set here too, under the master key.
 */
export default function Server() {
  const server = useLoad(() => api.get<ServerView>('/api/server'), [])
  if (server.error) return <ErrorBox error={server.error} onRetry={server.reload} />
  if (!server.data) return <Loading />
  const s = server.data
  const k = s.keys
  return (
    <>
      <PageHeader
        title="Server"
        description={
          <>
            You change these settings in <code>.env</code> on the server. Run <code>docker compose up -d</code> afterwards.
          </>
        }
        docs={CONFIGURATION}
      />
      {s.problems.length > 0 && (
        <Notice kind="error">
          {s.problems.length === 1 ? 'A setting chiro cannot use:' : 'Settings chiro cannot use:'}
          <ul>
            {s.problems.map((p) => (
              <li key={p}>{p}</li>
            ))}
          </ul>
        </Notice>
      )}
      <section className="panel" aria-labelledby="server-this">
        <h2 id="server-this">This instance</h2>
        <dl className="facts">
          <dt>Version</dt>
          <dd>
            {s.version} <span className="muted">({s.commit.slice(0, 7)})</span>
          </dd>
          <dt>Address</dt>
          <dd>{s.publicUrl ? <code>{s.publicUrl}</code> : <span className="muted">not set (CHIRO_PUBLIC_URL)</span>}</dd>
          <dt>Vault</dt>
          <dd>
            <code>{s.vault}</code>
          </dd>
          <dt>Data folder</dt>
          <dd>{s.data ? <code>{s.data}</code> : <span className="muted">none it can write</span>}</dd>
          <dt>Companions</dt>
          <dd>
            {Object.keys(s.companions).length === 0 ? (
              <span className="muted">none (COMPOSE_PROFILES)</span>
            ) : (
              Object.entries(s.companions).map(([name, address], i) => (
                <span key={name}>
                  {i > 0 && ', '}
                  {name} <span className="muted">at</span> <code>{address}</code>
                </span>
              ))
            )}
          </dd>
        </dl>
      </section>
      <section className="panel" aria-labelledby="server-services">
        <h2 id="server-services">Services</h2>
        <ServiceList services={s.services} />
        <p>
          <button onClick={server.reload}>Check again</button>
        </p>
      </section>
      <section className="panel" aria-labelledby="server-keys">
        <h2 id="server-keys">Keys and passwords</h2>
        <p className="muted">
          You add them where you need them: under <Link to="/ai">AI providers</Link>, under <Link to="/backups">Backups</Link> and in
          the <Link to="/setup?step=phone">phone step</Link> of the setup. A value from the environment takes precedence.
        </p>
        <dl className="facts">
          <dt>Master key</dt>
          <dd>
            <KeySource secret={k.masterKey} />
            {k.masterKey.source && !k.masterKey.problem && (
              <span className="muted">. Keep a copy outside the server. Without it, chiro can’t read what you saved here.</span>
            )}
          </dd>
          {k.store.file && (
            <>
              <dt>Kept in</dt>
              <dd>
                <code>{k.store.file}</code>
              </dd>
            </>
          )}
        </dl>
        <StoreNotice store={k.store} />
        {k.secrets.length === 0 ? (
          <p className="muted">None is set yet.</p>
        ) : (
          <ul className="key-fields server-keys">
            {k.secrets.map((x) => (
              <li key={x.name}>
                <KeyField secret={x} store={k.store} label={<code>{x.name}</code>} onChanged={() => server.reload()} />
              </li>
            ))}
          </ul>
        )}
      </section>
    </>
  )
}

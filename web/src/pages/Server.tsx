import { useEffect } from 'react'
import { api } from '../api.ts'
import { CONFIGURATION } from '../docs.ts'
import { useLoad } from '../hooks.ts'
import { KeyField, KeySource, StoreNotice } from '../keys.tsx'
import { Pushes } from '../pushes.tsx'
import { isPushToken } from '../pushtoken.ts'
import { ServiceList } from '../services.tsx'
import type { ServerView } from '../types.ts'
import { ErrorBox, FormPage, Loading, Notice, PageHeader } from '../ui.tsx'

/**
 * How this instance is configured, in one place: the services and where each setting comes
 * from, the companions, the pushes, and the keys and passwords. The settings come from chiro's environment;
 * the keys and passwords may be set here too, under the master key.
 */
export default function Server() {
  const server = useLoad(() => api.get<ServerView>('/api/server'), [])
  const loaded = !!server.data
  // The page is empty until its data is there, so the browser cannot scroll to #pushes itself.
  useEffect(() => {
    if (loaded && window.location.hash === '#pushes') document.getElementById('pushes')?.scrollIntoView()
  }, [loaded])
  if (server.error) return <ErrorBox error={server.error} onRetry={server.reload} />
  if (!server.data) return <Loading />
  const s = server.data
  const k = s.keys
  const secrets = k.secrets.filter((x) => !isPushToken(x.name, s))
  return (
    <FormPage
      header={
        <PageHeader
          title="Server"
          description={
            <>
              You change these settings in <code>.env</code> on the server. Run <code>docker compose up -d</code> afterwards.
            </>
          }
          docs={CONFIGURATION}
        />
      }
    >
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
        <div className="section-head">
          <h2 id="server-services">Services</h2>
          <button type="button" className="ghost" onClick={server.reload}>
            Check again
          </button>
        </div>
        <ServiceList services={s.services} />
      </section>
      <section className="panel" id="pushes" aria-labelledby="server-pushes">
        <h2 id="server-pushes">Pushes</h2>
        <Pushes server={s} onChanged={server.reload} />
      </section>
      <section className="panel" aria-labelledby="server-keys">
        <h2 id="server-keys">Keys and passwords</h2>
        <dl className="facts">
          <dt>Master key</dt>
          <dd>
            <KeySource secret={k.masterKey} />
            {k.masterKey.source && !k.masterKey.problem && (
              <span className="muted">. Keep a copy outside the server.</span>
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
        {secrets.length === 0 ? (
          <p className="muted">None is set yet.</p>
        ) : (
          <ul className="key-fields server-keys">
            {secrets.map((x) => (
              <li key={x.name}>
                <KeyField secret={x} store={k.store} label={<code>{x.name}</code>} onChanged={() => server.reload()} />
              </li>
            ))}
          </ul>
        )}
      </section>
    </FormPage>
  )
}

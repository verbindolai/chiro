import { GUIDE, HTTPS_GUIDE } from './docs.ts'
import type { ReactNode } from 'react'
import { KEYGEN } from './keys.tsx'
import type { SetupService } from './types.ts'
import { DocsLink, Link } from './ui.tsx'

/**
 * What each service does, and how to turn it on: with the reference compose file a
 * companion is one word in COMPOSE_PROFILES; otherwise, its address. The variables come from the server.
 */
const SERVICES: Record<SetupService['id'], { name: string; does: string; how: ReactNode }> = {
  address: {
    name: 'HTTPS address',
    does: 'Needed to sign in from other devices, such as your phone.',
    how: (
      <>
        Use Tailscale or a reverse proxy, then set <code>CHIRO_PUBLIC_URL</code> to the address.{' '}
        <DocsLink to={HTTPS_GUIDE}>How to set it up</DocsLink>
      </>
    ),
  },
  ocr: {
    name: 'OCR',
    does: 'Reads the text in scans, so that you can search it.',
    how: (
      <>
        It is part of chiro’s image, unless <code>CHIRO_OCR=off</code> is set. <code>CHIRO_OCR_LANGUAGES</code> sets the
        languages, for example <code>eng+fra</code>. The default is <code>deu+eng</code>.
      </>
    ),
  },
  pii: {
    name: 'Personal-data detection',
    does:
      'Replaces names, addresses and account numbers before a cloud client gets a document. ' +
      'Without it, cloud clients only see Open documents.',
    how: (
      <>
        Add <code>pii</code> to <code>COMPOSE_PROFILES</code> in <code>.env</code> and run <code>docker compose up -d</code>. It
        needs about 1.5 GB of memory while it works. <DocsLink to={GUIDE.redaction} />
      </>
    ),
  },
  injection: {
    name: 'Injection classifier',
    does: 'Checks documents for hidden instructions to an AI.',
    how: <>It is part of personal-data detection.</>,
  },
  semantic: {
    name: 'Semantic search',
    does: 'Finds documents by their meaning, not only by their words.',
    how: (
      <>
        Add <code>ollama</code> to <code>COMPOSE_PROFILES</code> in <code>.env</code> and run <code>docker compose up -d</code>.{' '}
        <DocsLink to={GUIDE.semanticSearch} />
      </>
    ),
  },
  secrets: {
    name: 'Master key',
    does:
      'Encrypts the keys and passwords you save in the web app, and your known secrets.',
    how: (
      <>
        In the folder with <code>compose.yaml</code>, run <code>{KEYGEN}</code>, then <code>docker compose up -d</code>. Keep a
        copy of the key outside the server. <DocsLink to={GUIDE.masterKey} />
      </>
    ),
  },
  pushes: {
    name: 'Pushes',
    does: 'Tells your phone when something needs your approval.',
    how: (
      <>
        Open chiro on each device that should get them, and turn them on there under <a href="/server#pushes">Pushes on the Server page</a>.
      </>
    ),
  },
  backup: {
    name: 'Backups',
    does: 'Copies the vault to another disk, to cloud storage or to another server.',
    how: (
      <>
        Add a target under <Link to="/backups">Backups</Link>. <DocsLink to={GUIDE.backupSetup} />
      </>
    ),
  },
  classifier: {
    name: 'Cloud classifier',
    does: 'An AI model suggests folders for new files. Personal data is replaced first.',
    how: (
      <>
        Enter a key under <Link to="/ai">AI providers</Link>, then turn the classifier on under{' '}
        <Link to="/clients">Clients</Link>.
      </>
    ),
  },
}

/**
 * How to turn [id] on, for the pages that say so beside their own warning (Clients, Known secrets):
 * the same words as the service list, so there is one how-to per service.
 */
export function ServiceHow({ id }: { id: SetupService['id'] }) {
  return <>{SERVICES[id].how}</>
}

const DOTS: Record<SetupService['state'], string> = { on: 'ok', problem: 'bad', off: 'off' }

/** The services chiro uses, each on, off or with a problem, where it comes from, and how to turn it on. */
export function ServiceList({ services }: { services: SetupService[] }) {
  return (
    <ul className="setup-services">
      {services.map((s) => {
        const about = SERVICES[s.id]
        if (!about) return null
        return (
          <li key={s.id} className={`row setup-service service-${s.state}`}>
            <div className="setup-service-head">
              <span className={`dot dot-${DOTS[s.state]}`} aria-hidden="true" />
              <strong>{about.name}</strong>
              <span className="muted">{s.state === 'off' ? 'off' : (s.detail ?? s.state)}</span>
            </div>
            <p className="muted">
              {about.does}
              {s.source && (
                <>
                  {' '}
                  From {s.source.startsWith('the ') ? s.source : <code>{s.source}</code>}.
                </>
              )}
            </p>
            {s.state !== 'on' && (
              <details className="setup-how">
                <summary>How to turn it on</summary>
                <p>{about.how}</p>
                {s.variables.length > 0 && (
                  <p className="muted">Variables: {s.variables.map((v, i) => [i > 0 && ', ', <code key={v}>{v}</code>])}</p>
                )}
              </details>
            )}
          </li>
        )
      })}
    </ul>
  )
}

import { HTTPS_GUIDE } from './docs.ts'
import { DocsLink, Notice } from './ui.tsx'

/**
 * What a browser sees where passkeys cannot work: chiro opened by an IP address or on
 * plain http, which is what most people try first. Why, the three usual ways to an https address,
 * and where the steps are. For the sign-in and the first setup.
 */
export function HttpsHelp({ reason, setup = false }: { reason?: string | null; setup?: boolean }) {
  const port = window.location.port || (window.location.protocol === 'https:' ? '443' : '80')
  return (
    <div className="https-help">
      <p className="lead">chiro needs an https address.</p>
      <p>
        You sign in with a passkey, and passkeys only work at an https address with a host name, such as{' '}
        <code>https://chiro.example.org</code>, or on <code>localhost</code>.
      </p>
      {reason && <Notice kind="warn">{reason.endsWith('.') ? reason : `${reason}.`}</Notice>}
      <h2>How to get one</h2>
      <ul className="setup-how">
        <li>
          <strong>With Tailscale:</strong> run <code>tailscale serve --bg --https=8443 http://127.0.0.1:{port}</code> on the
          server.
        </li>
        <li>
          <strong>With a reverse proxy</strong> you already have, such as Caddy, Traefik or nginx: give chiro a host name
          there and point it to port {port} of this server.
        </li>
      </ul>
      <p>
        Then set <code>CHIRO_PUBLIC_URL</code> to this address in <code>.env</code> and run <code>docker compose up -d</code>.
        {setup ? ' You find the new setup link in chiro’s log.' : ' After that, sign in there.'}
      </p>
      <p>
        <DocsLink to={HTTPS_GUIDE}>All steps in the install guide</DocsLink>
      </p>
    </div>
  )
}

import { useState } from 'react'
import { Copy, Notice } from './ui.tsx'

/**
 * How to connect an MCP client with a new token: Claude Desktop's config, Claude Code's command or
 * the address and header for any other client, ready to copy. For the setup's client step and the
 * Clients page, the only two places a token is shown.
 */
export function ClientConfigs({ token }: { token: string }) {
  const [tab, setTab] = useState<'desktop' | 'code' | 'other'>('desktop')
  const [key, setKey] = useState('chiro')
  const url = `${window.location.origin}/mcp`
  const http = window.location.protocol === 'http:'
  // Plain http beyond this computer: the token would cross the network in clear.
  const exposed = http && !['localhost', '127.0.0.1', '[::1]'].includes(window.location.hostname)
  const server = key.trim().replace(/[^A-Za-z0-9_-]+/g, '-') || 'chiro'
  const entry = {
    command: 'npx',
    args: ['-y', 'mcp-remote', url, ...(http ? ['--allow-http'] : []), '--header', 'Authorization:${CHIRO_AUTH}'],
    env: { CHIRO_AUTH: `Bearer ${token}` },
  }
  const whole = JSON.stringify({ mcpServers: { [server]: entry } }, null, 2)
  const partial = `"${server}": ${JSON.stringify(entry, null, 2)}`
  const code = `claude mcp add --transport http ${server} ${url} --header "Authorization: Bearer ${token}"`
  return (
    <>
      <div className="setup-config-head">
        <div className="segmented" role="tablist" aria-label="Client">
          {(
            [
              ['desktop', 'Claude Desktop'],
              ['code', 'Claude Code'],
              ['other', 'Another client'],
            ] as const
          ).map(([id, label]) => (
            <button
              key={id}
              role="tab"
              aria-selected={tab === id}
              className={tab === id ? 'active' : ''}
              onClick={() => setTab(id)}
            >
              {label}
            </button>
          ))}
        </div>
        <label className="setup-key">
          Name in the config
          <input value={key} onChange={(e) => setKey(e.target.value)} maxLength={40} />
        </label>
      </div>
      {exposed && (
        <Notice kind="warn">
          This page uses http, so others on the network could read the token. Connect clients through chiro’s https address.
        </Notice>
      )}
      {tab === 'desktop' && (
        <ol className="setup-how-list">
          <li>
            In Claude Desktop: Settings, Developer, Edit Config. That opens <code>claude_desktop_config.json</code> (on a Mac
            in <code>~/Library/Application Support/Claude/</code>, on Windows in <code>%APPDATA%\Claude\</code>).
          </li>
          <li>
            If the file is empty, or has no <code>mcpServers</code>, make it this:
            <Snippet text={whole} />
            If it already has <code>mcpServers</code>, add this entry inside it, separated by a comma:
            <Snippet text={partial} />
          </li>
          <li>
            Quit Claude Desktop completely and start it again. Node.js must be installed. On a Mac, allow access to the local
            network when asked.
          </li>
        </ol>
      )}
      {tab === 'code' && (
        <>
          <p>In a terminal on the computer that runs Claude Code:</p>
          <Snippet text={code} />
          <p className="muted">
            Add <code>--scope user</code> to use it in all your projects.
          </p>
        </>
      )}
      {tab === 'other' && (
        <>
          <p>Address (MCP over streamable HTTP):</p>
          <Snippet text={url} />
          <p>Header for every request:</p>
          <Snippet text={`Authorization: Bearer ${token}`} />
        </>
      )}
    </>
  )
}

function Snippet({ text }: { text: string }) {
  return (
    <div className="snippet">
      <pre>{text}</pre>
      <Copy text={text} />
    </div>
  )
}

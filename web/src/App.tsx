import { useCallback, useEffect, useState, useSyncExternalStore, type ReactNode } from 'react'
import { api, CHANGED, onSignedOut, setCsrf } from './api.ts'
import Ai from './pages/Ai.tsx'
import Backups from './pages/Backups.tsx'
import Chats from './pages/Chat.tsx'
import { ChatPanel, ChatThread } from './pages/ChatThread.tsx'
import Clients from './pages/Clients.tsx'
import Connect from './pages/Connect.tsx'
import Doctor from './pages/Doctor.tsx'
import Encryption from './pages/Encryption.tsx'
import Document from './pages/Document.tsx'
import Enroll from './pages/Enroll.tsx'
import Import from './pages/Import.tsx'
import Filing from './pages/Filing.tsx'
import Inbox from './pages/Inbox.tsx'
import Mirrors from './pages/Mirrors.tsx'
import OfflineAccess from './pages/OfflineAccess.tsx'
import Ocr from './pages/Ocr.tsx'
import Overview from './pages/Overview.tsx'
import Passkeys from './pages/Passkeys.tsx'
import Plans from './pages/Plans.tsx'
import Policies from './pages/Policies.tsx'
import Requests from './pages/Requests.tsx'
import Secrets from './pages/Secrets.tsx'
import Server from './pages/Server.tsx'
import Setup from './pages/Setup.tsx'
import Shared from './pages/Shared.tsx'
import SetupSteps from './pages/SetupSteps.tsx'
import SignIn from './pages/SignIn.tsx'
import Trash from './pages/Trash.tsx'
import Vault from './pages/Vault.tsx'
import type { Names, Session } from './types.ts'
import { Icon, Wordmark, type IconName } from './icons.tsx'
import { StartPage, Waiting } from './startpage.tsx'
import { lock } from './unlock.ts'
import { UnlockedBar } from './unlockview.tsx'
import { currentInstallation, reportLoss } from './deviceMirrors.ts'
import { dropMark } from './offlineKept.ts'
import { lockOtherReaders, readerInstalled, restoreReader } from './offlineShell.ts'
import { opensReader, startSession } from './offlineStart.ts'
import { testRecord } from './shared.ts'
import { PALETTE_KEY, buildName } from './format.ts'
import { tabTitle } from './names.ts'
import { useLoad, useMedia, useRemembered } from './hooks.ts'
import { forgetChat, hasChatDrafts, isChatPath, leftFrom, panelNow, ROOM, ROOM_FOR_NAMES, watchPanel } from './chatpanel.ts'
import { keepPages, keptPages } from './scan.ts'
import { forgetDrafts, hasDrafts } from './suggested.ts'
import { sessionNow } from './offlineRemote.ts'
import { SearchPalette, type PageLink } from './palette.tsx'
import { match, navigate, useLocation } from './router.ts'
import { ConfirmDialog, Link } from './ui.tsx'

type Counts = { inbox: number; plans: number; approvals: number }
/** `/api/counts`: the counts, and where backups go unencrypted. */
type CountsAnswer = Counts & { unencryptedBackups?: string[]; keysLocked?: string | null }

type Group = 'Archive' | 'Gate' | 'Tools'

type PageContext = { signOut: () => void; names: Names; setNames: (names: Names) => void }

type Page = {
  path: string
  label?: string
  icon?: IconName
  group?: Group
  /** Which count the navigation shows beside it. */
  count?: keyof Counts
  render: (params: Record<string, string>, ctx: PageContext) => ReactNode
}

/** Every page; those with a label are in the navigation, in this order, under their group. */
const PAGES: Page[] = [
  { path: '/', label: 'Overview', icon: 'overview', group: 'Archive', render: (_, ctx) => <Overview names={ctx.names} /> },
  { path: '/inbox', label: 'Inbox', icon: 'inbox', group: 'Archive', count: 'inbox', render: () => <Inbox /> },
  // The owner's filing rules, a page of the inbox.
  { path: '/inbox/filing', render: () => <Filing /> },
  // What another app shared with chiro on this device (the share target), until the owner adds it.
  { path: '/inbox/shared', render: () => <Shared /> },
  { path: '/vault', label: 'Vault', icon: 'vault', group: 'Archive', render: () => <Vault /> },
  // Search and browse became the Vault; their old addresses lead there.
  { path: '/search', render: () => <Redirect to={`/vault${window.location.search}`} /> },
  { path: '/browse', render: () => <Redirect to={`/vault${window.location.search}`} /> },
  { path: '/documents/:id', render: (p) => <Document key={p.id} id={p.id} /> },
  { path: '/offline-access', label: 'Offline access', icon: 'download', group: 'Archive', render: () => <OfflineAccess /> },
  { path: '/chat', label: 'Chat', icon: 'chat', group: 'Archive', render: () => <ChatThread id={null} /> },
  // Chat opens a new conversation, made with its first question. It and one that is there are the
  // same page, so the first question goes on when the address gets the new conversation's id.
  { path: '/chat/new', render: () => <Redirect to="/chat" /> },
  { path: '/chat/all', render: () => <Chats /> },
  { path: '/chat/:id', render: (p) => <ChatThread id={p.id} /> },
  { path: '/plans', label: 'Plans', icon: 'plans', group: 'Archive', count: 'plans', render: () => <Plans /> },
  {
    path: '/requests',
    label: 'Approvals',
    icon: 'approvals',
    group: 'Archive',
    count: 'approvals',
    render: () => <Requests />,
  },
  { path: '/trash', label: 'Trash', icon: 'trash', group: 'Archive', render: () => <Trash /> },
  { path: '/clients', label: 'Clients', icon: 'clients', group: 'Gate', render: () => <Clients /> },
  // The models chiro calls itself, beside the clients that call chiro.
  { path: '/ai', label: 'AI providers', icon: 'cloud', group: 'Gate', render: () => <Ai /> },
  { path: '/mirrors', label: 'Mirrors', icon: 'mirrors', group: 'Gate', render: () => <Mirrors /> },
  { path: '/policies', label: 'Policies', icon: 'policies', group: 'Gate', render: () => <Policies /> },
  { path: '/secrets', label: 'Known secrets', icon: 'secrets', group: 'Gate', render: () => <Secrets /> },
  // Documents as files the server cannot open: keys and passkeys. Turned on under Policies.
  { path: '/encryption', label: 'Encryption', icon: 'lock', group: 'Gate', render: () => <Encryption /> },
  { path: '/ocr', label: 'OCR', icon: 'ocr', group: 'Tools', render: () => <Ocr /> },
  { path: '/import', label: 'Import', icon: 'import', group: 'Tools', render: () => <Import /> },
  { path: '/backups', label: 'Backups', icon: 'backup', group: 'Tools', render: () => <Backups /> },
  // The vault checked against its format.
  { path: '/doctor', label: 'Doctor', icon: 'doctor', group: 'Tools', render: () => <Doctor /> },
  { path: '/connect', render: () => <Connect /> },
  // The setup's steps after the vault; the Overview's checklist leads here.
  { path: '/setup', render: () => <SetupSteps /> },
  {
    path: '/passkeys',
    label: 'Passkeys',
    icon: 'passkeys',
    group: 'Tools',
    render: (_, ctx) => <Passkeys onSignedOut={ctx.signOut} />,
  },
  // How this instance is configured.
  { path: '/server', label: 'Server', icon: 'settings', group: 'Tools', render: (_, ctx) => <Server names={ctx.names} onNames={ctx.setNames} /> },
]

const GROUPS: Group[] = ['Archive', 'Gate', 'Tools']

/** The pages the search palette can go to: those in the navigation. */
const pageLinks = (pages: Page[]): PageLink[] => pages.filter((p) => p.label && p.icon).map((p) => ({ label: p.label!, path: p.path, icon: p.icon! }))

/** The phone's tab bar: what the owner does most from a phone; "More" opens the whole navigation. */
const TABS = ['/', '/inbox', '/vault', '/requests']

function isActive(pagePath: string, path: string) {
  return pagePath === '/' ? path === '/' : path === pagePath || path.startsWith(`${pagePath}/`)
}

export default function App() {
  const [session, setSession] = useState<Session | null>(null)
  const [error, setError] = useState<string | null>(null)
  // Whether the offline documents of this device can open instead of the page.
  const [offline, setOffline] = useState(false)

  const load = useCallback(() => {
    api.get<Session>('/api/session').then(
      (s) => {
        setCsrf(s.csrf ?? null)
        setError(null)
        setSession(s)
      },
      () => setError('chiro is not reachable.'),
    )
  }, [])

  // The first answer decides what opens. A connection can also hang without ever failing: a device
  // with offline documents then opens those instead of waiting on.
  useEffect(() => {
    let live = true
    const stored = offlineHere().catch(() => false)
    void stored.then((here) => {
      if (live) setOffline(here && opensReader(window.location.pathname))
    })
    startSession(sessionNow, stored).then(
      (s) => {
        if (live) setSession(s)
        // The next sync tries again, and shows why it fails.
        restoreReader().catch(() => undefined)
      },
      async () => {
        const reader = await stored && opensReader(window.location.pathname)
        if (!live) return
        if (reader) window.location.replace('/offline')
        else setError('chiro is not reachable.')
      },
    )
    return () => {
      live = false
    }
  }, [])
  // A 401 anywhere: ask the server again, which also says how to sign in. The vault's key goes
  // with the session: whoever signs in next in this tab unlocks for themselves.
  useEffect(
    () =>
      onSignedOut(() => {
        forgetChat()
        forgetDrafts()
        keepPages([])
        lock()
        lockOtherReaders()
        load()
      }),
    [load],
  )

  if (error) {
    return <Unreachable error={error} onRetry={() => {
      setError(null)
      load()
    }} />
  }
  if (!session) return <Connecting offline={offline} />
  // The link from `chiro passkeys enroll` works before anyone is signed in.
  if (window.location.pathname === '/enroll') return <Enroll onSignedIn={load} />
  // The code of `chiro import --server` from another computer, which may make the vault itself.
  if (window.location.pathname === '/connect' && session.signedIn && session.setup?.vault === 'blank') return <Connect />
  // A new chiro: the setup code makes the owner's passkey, then the owner makes the vault.
  const setup = session.setup
  // A folder of someone's files, or one chiro cannot write: chiro serves no vault and says why, signed in or not.
  if (
    setup?.vault === 'none' ||
    setup?.vault === 'foreign' ||
    setup?.vault === 'unwritable' ||
    (!session.signedIn && setup?.open) ||
    (session.signedIn && setup?.vault === 'blank')
  ) {
    return (
      <Setup
        session={session}
        onChanged={(to) => {
          load()
          if (session.signedIn) navigate(to ?? '/', { replace: true })
        }}
      />
    )
  }
  if (!session.signedIn) return <SignIn session={session} onSignedIn={load} />
  return (
    <Shell
      session={session}
      setNames={(names) => setSession({ ...session, names })}
      signOut={() => {
        forgetChat()
        forgetDrafts()
        keepPages([])
        lock()
        lockOtherReaders()
        setCsrf(null)
        load()
        navigate('/')
      }}
    />
  )
}

/**
 * Whether this browser holds offline documents, or the sample, and the app to open them. Where the
 * browser cannot open the database that says so, the stored app is sign enough: /offline shows the error.
 */
const offlineHere = async () =>
  await (async () => !!(await currentInstallation() ?? await testRecord()))().catch(() => true) && await readerInstalled()

/** Until the server says who is signed in. Nobody has to wait for it to read what is on the device. */
function Connecting({ offline }: { offline: boolean }) {
  return (
    <StartPage foot={offline && <a href="/offline">Open offline documents</a>}>
      <Waiting what="Connecting" />
    </StartPage>
  )
}

/** No answer from the server: what this device keeps opens without it. */
function Unreachable({ error, onRetry }: { error: string; onRetry: () => void }) {
  const local = useLoad(currentInstallation, [])
  return (
    <StartPage>
      <h2>No connection</h2>
      <p className="muted" role="alert">{error}</p>
      {local.data && <a className="button primary start-go" href="/offline">Open offline documents</a>}
      <button type="button" className={local.data ? 'start-go' : 'primary start-go'} onClick={onRetry}>Try again</button>
    </StartPage>
  )
}

function Shell({ session, setNames, signOut }: { session: Session; setNames: (names: Names) => void; signOut: () => void }) {
  const names = session.names ?? {}
  const title = tabTitle(names.vault)
  useEffect(() => {
    document.title = title
    // Signed out, the tab does not name the vault any more.
    return () => {
      document.title = tabTitle()
    }
  }, [title])
  const { path, query } = useLocation()
  const search = query.toString()
  // The chat stands beside every page but its own, where the window has room for both.
  const panel = useSyncExternalStore(watchPanel, panelNow)
  const room = useMedia(ROOM)
  const beside = panel.open && room && !isChatPath(path)
  // The navigation shows only its icons when the owner collapsed it, or while the chat needs the room.
  const [sidebar, setSidebar] = useRemembered('chiro.sidebar', 'open', ['open', 'collapsed'])
  const roomForNames = useMedia(ROOM_FOR_NAMES)
  const squeezed = beside && !roomForNames
  const collapsed = sidebar === 'collapsed'
  const narrow = collapsed || squeezed
  useEffect(() => {
    if (!isChatPath(path)) leftFrom(search ? `${path}?${search}` : path)
  }, [path, search])
  const [menu, setMenu] = useState<string | null>(null)
  const [palette, setPalette] = useState(false)
  // What a reload would lose, while the owner is asked about it.
  const [losing, setLosing] = useState<string | null>(null)
  // The menu closes on its own when the page changes.
  const open = menu === path
  const counts = useCounts(path)

  // ⌘K or Ctrl+K anywhere opens the search palette; "/" outside a field too, or in
  // the Vault its own box. Escape closes the menu.
  useEffect(() => {
    function onKey(event: KeyboardEvent) {
      if ((event.metaKey || event.ctrlKey) && !event.altKey && !event.shiftKey && event.key.toLowerCase() === 'k') {
        event.preventDefault()
        setPalette((open) => !open)
        return
      }
      const target = event.target instanceof Element ? event.target : null
      const typing = target?.closest('input, textarea, select, [contenteditable="true"]')
      if (event.key === '/' && !typing && !event.metaKey && !event.ctrlKey && !event.altKey) {
        event.preventDefault()
        const box = document.getElementById('vault-search') as HTMLInputElement | null
        if (box && box.offsetParent !== null) box.focus()
        else setPalette(true)
      }
      if (event.key === 'Escape') setMenu(null)
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])

  const pages = session.offlinePreview ? PAGES : PAGES.filter((p) => p.path !== '/offline-access')
  let content: ReactNode = <NotFound />
  for (const page of pages) {
    const params = match(page.path, path)
    if (params) {
      content = page.render(params, { signOut, names, setNames })
      break
    }
  }

  const count = (p: Page) => (p.count && counts && counts[p.count] > 0 ? counts[p.count] : 0)

  return (
    <div className={`shell${beside ? ' beside' : ''}${narrow ? ' narrow' : ''}`}>
      <header className="topbar">
        <Link to="/" className="brand" aria-label="chiro, overview">
          <Wordmark />
        </Link>
        {names.vault && <span className="vault-name">{names.vault}</span>}
        <button type="button" className="icon-button topbar-search" aria-label="Search" aria-haspopup="dialog" onClick={() => setPalette(true)}>
          <Icon name="search" size={22} />
        </button>
      </header>
      <nav id="main-nav" className={`sidebar ${open ? 'open' : ''}`} aria-label="Main">
        <div className="sidebar-head">
          <Link to="/" className="brand" aria-label="chiro, overview">
            <Wordmark />
          </Link>
          {!squeezed && (
            <button
              type="button"
              className="icon-button sidebar-toggle"
              aria-label={collapsed ? 'Expand sidebar' : 'Collapse sidebar'}
              title={collapsed ? 'Expand sidebar' : 'Collapse sidebar'}
              onClick={() => setSidebar(collapsed ? 'open' : 'collapsed')}
            >
              <Icon name="sidebar" />
            </button>
          )}
        </div>
        {names.vault && <p className="vault-name" title={names.vault}>{names.vault}</p>}
        <button
          type="button"
          className="sidebar-search"
          aria-label="Search"
          title={narrow ? `Search (${PALETTE_KEY})` : undefined}
          aria-haspopup="dialog"
          aria-keyshortcuts="Meta+K Control+K"
          onClick={() => setPalette(true)}
        >
          <Icon name="search" size={16} />
          <span>Search</span>
          <kbd aria-hidden="true">{PALETTE_KEY}</kbd>
        </button>
        {GROUPS.map((group) => (
          <div className="nav-group" key={group}>
            <h2 className="nav-group-title">{group}</h2>
            <ul>
              {pages.filter((p) => p.label && p.group === group).map((p) => {
                const active = isActive(p.path, path)
                const n = count(p)
                return (
                  <li key={p.path}>
                    <Link
                      // With the chat beside the page, Chat gives that conversation the whole page.
                      to={beside && p.path === '/chat' && panel.id ? `/chat/${panel.id}` : p.path}
                      className={active ? 'active' : ''}
                      aria-current={active ? 'page' : undefined}
                      title={narrow ? p.label : undefined}
                    >
                      {p.icon && <Icon name={p.icon} />}
                      <span className="nav-label">{p.label}</span>
                      {n > 0 && (
                        <span className="count" aria-label={`${n} waiting`}>
                          {n}
                        </span>
                      )}
                    </Link>
                  </li>
                )
              })}
            </ul>
          </div>
        ))}
        <div className="sidebar-foot">
          <Link to="/server" title="This chiro">
            <Icon name="settings" size={16} />
            <span>chiro {buildName(session.version, session.commit)}</span>
          </Link>
          <button
            type="button"
            className="icon-button"
            aria-label="Reload chiro"
            title="Reload chiro"
            onClick={() => {
              const lost = unsaved()
              if (lost) setLosing(lost)
              else window.location.reload()
            }}
          >
            <Icon name="reload" size={16} />
          </button>
        </div>
      </nav>
      {open && <div className="scrim" aria-hidden="true" onClick={() => setMenu(null)} />}
      <main className="content">
        {/* Every page in one container: up to 1400 px, centred on a wider screen. */}
        <div className="frame">
          <UnlockedBar />
          {counts?.keysLocked && (
            <div className="warning-bar" role="status">
              <span>
                <strong>chiro can’t read the keys and passwords you saved.</strong> {counts.keysLocked}{' '}
                <Link to="/server">Server</Link>
              </span>
            </div>
          )}
          {session.offlinePreview && path !== '/offline-access' && <LostDocuments path={path} />}
          {counts?.unencryptedBackups?.map((target) => <BackupWarning key={target} target={target} />)}
          {content}
        </div>
      </main>
      {beside && <ChatPanel id={panel.id} />}
      {losing && (
        <ConfirmDialog
          title="Reload chiro?"
          confirm="Reload"
          danger
          onConfirm={async () => {
            window.location.reload()
            return null
          }}
          onClose={() => setLosing(null)}
        >
          <p>{losing} will be lost.</p>
        </ConfirmDialog>
      )}
      {palette && <SearchPalette pages={pageLinks(pages)} onClose={() => setPalette(false)} />}
      <nav className="tabbar" aria-label="Shortcuts">
        {TABS.map((to) => {
          const p = PAGES.find((x) => x.path === to)!
          const active = !open && isActive(p.path, path)
          const n = count(p)
          return (
            <Link key={to} to={to} className={active ? 'active' : ''} aria-current={active ? 'page' : undefined}>
              <Icon name={p.icon!} size={22} />
              <span>{p.label}</span>
              {n > 0 && (
                <span className="badge" aria-label={`${n} waiting`}>
                  {n}
                </span>
              )}
            </Link>
          )
        })}
        <button
          className={open ? 'active' : ''}
          aria-expanded={open}
          aria-controls="main-nav"
          onClick={() => setMenu(open ? null : path)}
        >
          <Icon name={open ? 'close' : 'menu'} size={22} />
          <span>More</span>
        </button>
      </nav>
    </div>
  )
}

/** What this page holds in memory only, so that a reload would lose it; null when there is nothing. */
function unsaved(): string | null {
  const lost = [
    hasDrafts() && 'changes in the inbox that you have not filed',
    keptPages().length > 0 && 'photographed pages that are not in the inbox yet',
    hasChatDrafts() && 'a chat message that you have not sent',
  ].filter((what) => what !== false)
  if (lost.length === 0) return null
  const text = lost.join(' and ')
  return text[0].toUpperCase() + text.slice(1)
}

/** What waits for the owner: asked again on every page change and every minute. */
function useCounts(path: string): CountsAnswer | null {
  const [counts, setCounts] = useState<CountsAnswer | null>(null)
  useEffect(() => {
    let live = true
    const load = () =>
      api.get<CountsAnswer>('/api/counts').then(
        (c) => {
          if (live) setCounts(c)
        },
        () => undefined,
      )
    void load()
    const timer = window.setInterval(() => void load(), 60_000)
    window.addEventListener(CHANGED, load)
    return () => {
      live = false
      window.clearInterval(timer)
      window.removeEventListener(CHANGED, load)
    }
  }, [path])
  return counts
}

/** The browser deleted this device's offline documents: a bar until they are set up again or the owner dismisses it. */
function LostDocuments({ path }: { path: string }) {
  const lost = useLoad(reportLoss, [path])
  const [dismissed, setDismissed] = useState(false)
  if (!lost.data || dismissed) return null
  return (
    <div className="warning-bar" role="status">
      <span>
        <strong>The browser deleted the offline documents on this device.</strong> Your vault didn’t change. <Link to="/offline-access">Set up again</Link>
      </span>
      <button type="button" className="ghost small" aria-label="Dismiss the warning" onClick={() => {
        dropMark()
        setDismissed(true)
      }}>
        Dismiss
      </button>
    </div>
  )
}

/**
 * Backups go off the server without a password: a bar on every page until the owner
 * dismisses it. The dismissal is remembered in this browser for this target; a new target warns again.
 */
function BackupWarning({ target }: { target: string }) {
  const key = `chiro.backup-warning-dismissed:${target}`
  const [dismissed, setDismissed] = useState(() => {
    try {
      return window.localStorage.getItem(key) === '1'
    } catch {
      return false
    }
  })
  if (dismissed) return null
  function dismiss() {
    try {
      window.localStorage.setItem(key, '1')
    } catch {
      // Private windows may refuse; the bar then goes for this page view only.
    }
    setDismissed(true)
  }
  return (
    <div className="warning-bar" role="status">
      <span>
        <strong>Your backups are not encrypted.</strong> Anyone with access to <code>{target}</code> can read the whole vault. <Link to="/backups">Backups</Link>
      </span>
      <button type="button" className="ghost small" onClick={dismiss} aria-label="Dismiss the warning">
        Dismiss
      </button>
    </div>
  )
}

function Redirect({ to }: { to: string }) {
  useEffect(() => navigate(to, { replace: true }), [to])
  return null
}

function NotFound() {
  return (
    <>
      <h1>Not here</h1>
      <p>
        chiro has no page at this address. <Link to="/">Back to the overview</Link>.
      </p>
    </>
  )
}

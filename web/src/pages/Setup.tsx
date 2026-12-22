import { useEffect, useRef, useState, type ReactNode } from 'react'
import { api, ApiError, message } from '../api.ts'
import { GUIDE } from '../docs.ts'
import { count } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { Wordmark } from '../icons.tsx'
import { useLocation } from '../router.ts'
import type { Session } from '../types.ts'
import { DocsLink, Loading, Notice, TierBadge } from '../ui.tsx'
import { createPasskey, passkeyError, passkeysAvailable } from '../webauthn.ts'
import { BrowserImport, ConnectForm, Picker, ServerFolderImport, type Picked } from './Import.tsx'
import { SETUP_STEPS } from '../setup.ts'
import { HttpsHelp } from '../https.tsx'

type Options = { ceremony: string; publicKey: Record<string, unknown> }

type SchemeFolder = { folder: string; tier?: string | null; about?: string | null; ids?: string | null }
type SchemeRule = { name: string; tier?: string | null; holdYears?: number | null }
type Structure = {
  language: string
  areas: { folder: string; tier?: string | null; categories: SchemeFolder[] }[]
  rules?: SchemeRule[]
}
type Answer = string[] | string | boolean
type Question = { id: string; kind: 'any' | 'one' | 'yes_or_no'; options: string[]; default: Answer }
type SetupView = { vault: 'blank' | 'ready'; structures: Structure[]; questions?: Question[] }


/**
 * First setup: what a new chiro shows until it has an owner and a vault. Before the
 * owner's passkey, only the setup code from the server's log opens anything; after it, the owner's
 * session does, as everywhere in the app.
 */
export default function Setup({ session, onChanged }: { session: Session; onChanged: (to?: string) => void }) {
  // A link followed from here (an import's "plans to review", say) leaves the setup for the app.
  const { path, query } = useLocation()
  const search = query.toString()
  const here = search ? `${path}?${search}` : path
  const shown = useRef(here)
  const signedIn = session.signedIn
  useEffect(() => {
    if (!signedIn || here === shown.current) return
    shown.current = here
    onChanged(here)
  }, [here, signedIn, onChanged])

  if (session.setup?.vault === 'none') {
    return (
      <Frame>
        <NoVault />
      </Frame>
    )
  }
  if (session.setup?.vault === 'foreign') {
    return (
      <Frame>
        <NotAVault />
      </Frame>
    )
  }
  if (!session.signedIn) {
    return (
      <Frame step={0}>
        <OwnerPasskey session={session} onSignedIn={onChanged} />
      </Frame>
    )
  }
  return (
    <Frame step={1}>
      <VaultStep onMade={onChanged} />
    </Frame>
  )
}

function Frame({ step, children }: { step?: number; children: ReactNode }) {
  return (
    <main className="sign-in setup">
      <h1>
        <Wordmark />
      </h1>
      {step !== undefined && (
        <ol className="setup-steps" aria-label="Setup">
          {SETUP_STEPS.map(({ title }, i) => (
            <li
              key={title}
              className={i < step ? 'done' : i === step ? 'current' : ''}
              aria-current={i === step ? 'step' : undefined}
            >
              {i + 1}. {title}
            </li>
          ))}
        </ol>
      )}
      {children}
    </main>
  )
}

function NoVault() {
  return (
    <>
      <p className="lead">chiro has no vault folder.</p>
      <p>
        With Docker, mount a folder for your documents at <code>/vault</code>. Without Docker, set <code>CHIRO_VAULT</code> to
        the folder. Then start chiro again.
      </p>
    </>
  )
}

/** A vault folder that holds files but no vault: chiro writes nothing there. */
function NotAVault() {
  return (
    <>
      <p className="lead">This folder contains files, but it is not a chiro vault.</p>
      <p>
        chiro didn’t change anything in it. Mount an empty folder at <code>/vault</code> instead and start chiro again. If you
        want to import these files, also mount this folder read-only at <code>/import</code>.
      </p>
      <p className="muted">You can see in chiro’s log which folder it is.</p>
    </>
  )
}

/** The code from the link in the server's log: `/setup#code=…`. Browsers never send what follows `#`. */
function codeFromAddress(): string {
  const hash = window.location.hash.replace(/^#/, '')
  return new URLSearchParams(hash).get('code') ?? ''
}

/** A name for the passkey, from what the browser says it runs on. */
function deviceName(): string {
  const ua = navigator.userAgent
  if (/iPhone/.test(ua)) return 'iPhone'
  if (/iPad/.test(ua)) return 'iPad'
  if (/Android/.test(ua)) return 'Android phone'
  if (/Mac OS X/.test(ua)) return 'Mac'
  if (/Windows/.test(ua)) return 'Windows PC'
  if (/Linux/.test(ua)) return 'Linux PC'
  return 'Passkey'
}

type Check = { state: 'checking' } | { state: 'valid' } | { state: 'refused'; error: string }

function OwnerPasskey({ session, onSignedIn }: { session: Session; onSignedIn: () => void }) {
  // Read, then taken out of the address bar: the code should not stay in the history. A newer link
  // opened in this tab changes only the part after `#`, which loads no page: read it then too.
  const [code, setCode] = useState(codeFromAddress)
  // Bumped for every link opened, so the same link opened again is checked again.
  const [opened, setOpened] = useState(0)
  const [check, setCheck] = useState<Check>({ state: 'checking' })
  const [name, setName] = useState(deviceName)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    function take() {
      const fresh = codeFromAddress()
      if (window.location.hash) window.history.replaceState(null, '', window.location.pathname)
      if (fresh) {
        setCheck({ state: 'checking' })
        setCode(fresh)
        setOpened((n) => n + 1)
      }
    }
    take()
    window.addEventListener('hashchange', take)
    return () => window.removeEventListener('hashchange', take)
  }, [])
  useEffect(() => {
    if (!code) return
    let current = true
    api.post('/api/setup/check', { code }).then(
      () => current && setCheck({ state: 'valid' }),
      (e) => current && setCheck({ state: 'refused', error: message(e) }),
    )
    return () => {
      current = false
    }
  }, [code, opened])

  // At an address where passkeys cannot work, the setup link cannot either: the way to one comes first.
  if (!code) return session.passkeys?.ready === false ? <HttpsHelp reason={session.passkeys.message} setup /> : <WhereTheLinkIs />
  if (check.state === 'checking') return <Loading what="Checking the setup link" />
  if (check.state === 'refused') {
    return (
      <>
        <Notice kind="error">{check.error}</Notice>
        <WhereTheLinkIs />
      </>
    )
  }

  const state = session.passkeys
  const elsewhere = state?.origin && state.origin !== window.location.origin ? state.origin : null
  if (elsewhere) {
    const link = `${elsewhere}/setup#code=${encodeURIComponent(code)}`
    return (
      <>
        <p className="lead">Set chiro up at its own address.</p>
        <p>
          A passkey only works at the address where you create it, so continue at <code>{elsewhere}</code>.
        </p>
        <p>
          <a className="button primary" href={link}>
            Continue there
          </a>
        </p>
      </>
    )
  }
  if (!state?.ready) return <HttpsHelp reason={state?.message} setup />
  const browserProblem = passkeysAvailable()
  if (browserProblem) {
    if (!window.isSecureContext) return <HttpsHelp setup />
    return <Notice kind="error">{browserProblem}</Notice>
  }

  async function create() {
    setBusy(true)
    setError(null)
    try {
      const options = await api.post<Options>('/api/passkeys/enroll/options', { code })
      const credential = await createPasskey(options.publicKey)
      await api.post('/api/passkeys/enroll', { ceremony: options.ceremony, code, credential, name: name.trim() })
      onSignedIn()
    } catch (e) {
      setError(e instanceof DOMException ? passkeyError(e) : message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <>
      <p className="lead">Create your passkey.</p>
      <p>
        You use it to sign in, for example with Face ID, a fingerprint, Windows Hello or a security key.
      </p>
      <form
        className="setup-form"
        onSubmit={(event) => {
          event.preventDefault()
          void create()
        }}
      >
        <div className="field">
          <label htmlFor="passkey-name">Name of this passkey</label>
          <input id="passkey-name" value={name} maxLength={60} onChange={(e) => setName(e.target.value)} />
        </div>
        <p>
          <button className="primary" type="submit" disabled={busy || !name.trim()}>
            Create a passkey
          </button>
        </p>
      </form>
      {error && <Notice kind="error">{error}</Notice>}
      <p className="muted">
        You can add passkeys for other devices later.
      </p>
    </>
  )
}

function WhereTheLinkIs() {
  return (
    <>
      <p className="lead">This chiro is not set up yet.</p>
      <p>Open the setup link from the server’s log to continue:</p>
      <ul>
        <li>
          With Compose: <code>docker compose logs chiro</code> in the folder with <code>compose.yaml</code>
        </li>
        <li>
          With Docker only: <code>docker logs chiro</code>, or the name of your container
        </li>
      </ul>
      <p className="muted">
        Look for the last line that starts with <code>Setup:</code>, because chiro creates a new link at every start.
      </p>
    </>
  )
}

/** What the starter scheme's answers mean, in the words of the vault step. */
const USES: Record<string, { label: string; hint: string }> = {
  private: { label: 'Private papers', hint: 'Finance, health, home, official letters and more' },
  kids: { label: 'Children in the household', hint: 'Family benefits, childcare and school' },
  study: { label: 'Studies or training', hint: 'University or apprenticeship, and how you pay for it' },
  employee: { label: 'A job, now or in the past', hint: 'Employers, payslips and applications' },
  business: { label: 'A business of my own', hint: 'Self-employed, freelance, a trade or a company' },
}
/** Children and studies add folders to the private areas: without private papers they add nothing. */
const UNDER_PRIVATE = ['kids', 'study']
const FORMS: Record<string, { label: string; hint: string }> = {
  small: { label: 'No VAT on its invoices', hint: 'A small business (Kleinunternehmer)' },
  vat: { label: 'Charges VAT', hint: 'Freelance or a sole trader' },
  company: { label: 'A company', hint: 'For example GmbH, UG or AG' },
}
const COUNTRIES: Record<string, string> = { de: 'Germany', at: 'Austria', ch: 'Switzerland', other: 'Another country' }

/** The country of the browser's time zone, as the starter scheme names it. */
function countryOfTimeZone(): string {
  const zone = Intl.DateTimeFormat().resolvedOptions().timeZone ?? ''
  const countries: Record<string, string> = {
    'Europe/Berlin': 'de',
    'Europe/Busingen': 'de',
    'Europe/Vienna': 'at',
    'Europe/Zurich': 'ch',
  }
  return countries[zone] ?? 'other'
}

/** The questions' defaults, the country guessed from the time zone. */
function firstAnswers(questions: Question[]): Record<string, Answer> {
  const answers: Record<string, Answer> = {}
  for (const q of questions) answers[q.id] = q.default
  const country = questions.find((q) => q.id === 'country')
  if (country && country.options.includes(countryOfTimeZone())) answers.country = countryOfTimeZone()
  return answers
}

function VaultStep({ onMade }: { onMade: (to?: string) => void }) {
  const [view, setView] = useState<SetupView | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [structure, setStructure] = useState<'starter' | 'system' | 'import'>('starter')
  const [language, setLanguage] = useState(navigator.language.toLowerCase().startsWith('de') ? 'de' : 'en')
  const [answers, setAnswers] = useState<Record<string, Answer>>({})
  const [shown, setShown] = useState<Structure | null>(null)
  const [previewError, setPreviewError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    api.get<SetupView>('/api/setup').then(
      (v) => {
        setView(v)
        setAnswers(firstAnswers(v.questions ?? []))
      },
      (e) => setLoadError(message(e)),
    )
  }, [])

  // The structure these answers make, asked shortly after the last change; a late answer to an
  // older question is dropped.
  const asked = useRef(0)
  useEffect(() => {
    if (!view?.questions?.length) return
    const query = new URLSearchParams({ language })
    for (const [id, value] of Object.entries(answers)) {
      query.set(id, Array.isArray(value) ? value.join(',') : String(value))
    }
    const ask = ++asked.current
    const timer = window.setTimeout(() => {
      api.get<Structure>(`/api/setup/preview?${query}`).then(
        (s) => {
          if (ask !== asked.current) return
          setShown(s)
          setPreviewError(null)
        },
        (e) => {
          if (ask === asked.current) setPreviewError(message(e))
        },
      )
    }, 150)
    return () => window.clearTimeout(timer)
  }, [view, language, answers])

  async function make() {
    setBusy(true)
    setError(null)
    try {
      await api.post('/api/setup/vault', { structure, language, ...(structure === 'starter' ? { answers } : {}) })
      onMade('/setup?step=policies')
    } catch (e) {
      // Made meanwhile (in a shell, or another browser): the app takes it from here.
      if (e instanceof ApiError && e.status === 409) onMade()
      else setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  if (loadError) return <Notice kind="error">{loadError}</Notice>
  if (!view) return <Loading />
  const preview =
    (shown?.language === language ? shown : null) ??
    view.structures.find((s) => s.language === language) ??
    view.structures[0]
  const questions = view.questions ?? []
  const uses = (answers.use as string[] | undefined) ?? []
  const nothing = structure === 'starter' && questions.some((q) => q.id === 'use') && uses.length === 0

  return (
    <>
      <p className="lead">Choose how to start your vault.</p>
      <p>
        chiro stores your documents as normal files in numbered folders. You can change the folders later.{' '}
        <DocsLink to={GUIDE.folders}>How the folders work</DocsLink>
      </p>
      <fieldset className="setup-choices">
        <legend className="visually-hidden">Start with</legend>
        <label className="choice">
          <input
            type="radio"
            name="structure"
            checked={structure === 'starter'}
            onChange={() => setStructure('starter')}
          />
          <span>
            <strong>The starter structure</strong>
            <span className="muted">
              Folders for private papers, a job or a business. You choose below what you need.
            </span>
          </span>
        </label>
        <label className="choice">
          <input
            type="radio"
            name="structure"
            checked={structure === 'system'}
            onChange={() => setStructure('system')}
          />
          <span>
            <strong>Only the System area</strong>
            <span className="muted">Only chiro’s settings and the inbox. You create all other folders yourself.</span>
          </span>
        </label>
        <label className="choice">
          <input
            type="radio"
            name="structure"
            checked={structure === 'import'}
            onChange={() => setStructure('import')}
          />
          <span>
            <strong>A folder you already have</strong>
            <span className="muted">
              chiro keeps its numbered folders and puts everything else into the inbox. You review it before anything is filed.
            </span>
          </span>
        </label>
      </fieldset>
      <div className="field setup-language">
        <label htmlFor="vault-language">Folder names in</label>
        <select id="vault-language" value={language} onChange={(e) => setLanguage(e.target.value)}>
          <option value="de">Deutsch</option>
          <option value="en">English</option>
        </select>
      </div>
      {structure === 'import' && <ImportStart language={language} onMade={onMade} />}
      {structure === 'starter' && questions.length > 0 && (
        <StarterQuestions
          questions={questions}
          answers={answers}
          onChange={(id, value) => setAnswers((a) => ({ ...a, [id]: value }))}
        />
      )}
      {structure === 'starter' && previewError && <Notice kind="error">{previewError}</Notice>}
      {structure === 'starter' && preview && !nothing && <StarterPreview structure={preview} />}
      {structure !== 'import' && (
        <>
          <p className="muted">
            Most folders start in the Redacted tier, where personal data is replaced before a cloud AI gets a document. You can
            change this later. <DocsLink to={GUIDE.tiers} />
          </p>
          {nothing && (
            <p className="muted">
              Choose at least one, or start with only the System area.
            </p>
          )}
          <p>
            <button className="primary" disabled={busy || nothing} onClick={() => void make()}>
              Create the vault
            </button>
          </p>
        </>
      )}
      {error && <Notice kind="error">{error}</Notice>}
    </>
  )
}

/**
 * The starter scheme's questions: what the vault is for, the business, the country. Nothing is
 * kept of the answers; they only choose the folders, their names and the starter rules.
 */
function StarterQuestions({
  questions,
  answers,
  onChange,
}: {
  questions: Question[]
  answers: Record<string, Answer>
  onChange: (id: string, value: Answer) => void
}) {
  const asked = (id: string) => questions.find((q) => q.id === id)
  const use = asked('use')
  const uses = (answers.use as string[] | undefined) ?? []
  const form = asked('form')
  const staff = asked('staff')
  const country = asked('country')
  const business = uses.includes('business')

  function toggle(option: string, on: boolean) {
    if (!use) return
    const chosen = new Set(uses)
    if (on) chosen.add(option)
    else chosen.delete(option)
    // Without private papers, children and studies add nothing: they go with it.
    if (!chosen.has('private')) UNDER_PRIVATE.forEach((o) => chosen.delete(o))
    // In the scheme's order, so the answers read the same however they were clicked.
    onChange('use', use.options.filter((o) => chosen.has(o)))
  }

  // Children and studies sit under private papers; the rest in the scheme's order.
  const top = use?.options.filter((o) => !UNDER_PRIVATE.includes(o)) ?? []
  const under = use?.options.filter((o) => UNDER_PRIVATE.includes(o)) ?? []
  const choice = (option: string, nested: boolean) => (
    <label key={option} className={nested ? 'choice nested' : 'choice'}>
      <input
        type="checkbox"
        checked={uses.includes(option)}
        disabled={nested && !uses.includes('private')}
        onChange={(e) => toggle(option, e.target.checked)}
      />
      <span>
        <strong>{USES[option]?.label ?? option}</strong>
        {USES[option] && <span className="muted">{USES[option].hint}</span>}
      </span>
    </label>
  )

  return (
    <div className="setup-questions">
      {use && (
        <fieldset className="setup-choices">
          <legend>What do you want to use it for?</legend>
          {top.flatMap((option) => [
            choice(option, false),
            ...(option === 'private' ? under : []).map((o) => choice(o, true)),
          ])}
        </fieldset>
      )}
      {business && form && (
        <fieldset className="setup-choices">
          <legend>Your business</legend>
          {form.options.map((option) => (
            <label key={option} className="choice">
              <input
                type="radio"
                name="business-form"
                checked={answers.form === option}
                onChange={() => onChange('form', option)}
              />
              <span>
                <strong>{FORMS[option]?.label ?? option}</strong>
                {FORMS[option] && <span className="muted">{FORMS[option].hint}</span>}
              </span>
            </label>
          ))}
          {staff && (
            <label className="choice">
              <input
                type="checkbox"
                checked={answers.staff === true}
                onChange={(e) => onChange('staff', e.target.checked)}
              />
              <span>
                <strong>It has employees</strong>
                <span className="muted">Also for mini-jobs. Adds a folder for their papers in the Sealed tier.</span>
              </span>
            </label>
          )}
        </fieldset>
      )}
      {country && (
        <div className="field setup-country">
          <label htmlFor="vault-country">Where you live, or where the business is</label>
          <select
            id="vault-country"
            value={String(answers.country)}
            onChange={(e) => onChange('country', e.target.value)}
          >
            {country.options.map((option) => (
              <option key={option} value={option}>
                {COUNTRIES[option] ?? option}
              </option>
            ))}
          </select>
          <p className="muted">
            Some folders and the retention time for business records depend on the country.
          </p>
        </div>
      )}
    </div>
  )
}

/** The folders and rules the vault would start with, folded to a line until opened. */
function StarterPreview({ structure }: { structure: Structure }) {
  const areas = structure.areas.length
  const categories = structure.areas.reduce((n, a) => n + a.categories.length, 0)
  const rules = structure.rules ?? []
  return (
    <details className="setup-preview">
      <summary>
        Show the folders: {count(areas, 'area')}, {count(categories, 'category', 'categories')}
        {rules.length > 0 && `, ${count(rules.length, 'rule')}`}
      </summary>
      <ul className="setup-tree">
        {structure.areas.map((area) => (
          <li key={area.folder}>
            <span className="setup-folder">
              {area.folder} <TierBadge tier={area.tier} compact />
            </span>
            <ul>
              {area.categories.map((c) => (
                <li key={c.folder}>
                  <span className="setup-folder">
                    {c.folder} <TierBadge tier={c.tier} compact />
                  </span>
                </li>
              ))}
            </ul>
          </li>
        ))}
      </ul>
      {rules.length > 0 && (
        <>
          <p className="muted">Rules in the vault’s policies:</p>
          <ul className="setup-rules">
            {rules.map((r) => (
              <li key={r.name}>
                {r.name}
                {r.tier && (
                  <>
                    {' '}
                    → <TierBadge tier={r.tier} compact />
                  </>
                )}
                {r.holdYears ? `, kept for ${count(r.holdYears, 'year')}` : ''}
              </li>
            ))}
          </ul>
        </>
      )}
    </details>
  )
}

/**
 * A new vault from an import: from this browser, the server's import folder or a laptop.
 * The preview runs on a scratch vault; the start makes the vault, then imports into it.
 */
function ImportStart({ language, onMade }: { language: string; onMade: (to?: string) => void }) {
  const folder = useLoad(() => api.get<{ path?: string | null }>('/api/imports/folder'), [])
  const [picked, setPicked] = useState<Picked[] | null>(null)
  const [server, setServer] = useState(false)
  const path = folder.data?.path
  const newVault = { language }
  const finished = () => onMade('/plans')

  if (picked) {
    return <BrowserImport files={picked} newVault={newVault} onDone={() => setPicked(null)} onFinished={finished} />
  }
  if (server && path) {
    return <ServerFolderImport path={path} newVault={newVault} onDone={() => setServer(false)} onFinished={finished} />
  }
  return (
    <>
      <Picker onPicked={setPicked} />
      {path && (
        <section className="panel">
          <h2>From the server’s folder</h2>
          <p>
            You can import the files in <code>{path}</code> on the server without uploading them.
          </p>
          <button className="primary" onClick={() => setServer(true)}>
            Preview its import
          </button>
        </section>
      )}
      <LaptopImport onMade={onMade} />
    </>
  )
}

/** The client CLI: its command, the code it shows, and on once it has made the vault. */
function LaptopImport({ onMade }: { onMade: (to?: string) => void }) {
  const made = useRef(onMade)
  useEffect(() => {
    made.current = onMade
  }, [onMade])
  // The laptop's import makes the vault when it starts: then the app takes over.
  useEffect(() => {
    const timer = window.setInterval(() => {
      api.get<Session>('/api/session').then(
        (s) => {
          if (s.setup?.vault === 'ready') made.current('/import')
        },
        () => undefined,
      )
    }, 3000)
    return () => window.clearInterval(timer)
  }, [])
  return (
    <section className="panel">
      <h2>From a laptop</h2>
      <p>On the laptop, with the chiro command line installed:</p>
      <pre>chiro import ~/Documents/Archive --server {window.location.origin}</pre>
      <p className="muted">
        It shows a code. Enter it here to let the laptop import for 12 hours. This page continues when the import starts.
      </p>
      <ConnectForm />
    </section>
  )
}

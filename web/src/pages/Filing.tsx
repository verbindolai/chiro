import { useState, type ReactNode } from 'react'
import { api, message } from '../api.ts'
import { emptyRule, FILING, inWords, movedRule } from '../filing.ts'
import { useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { navigate, useLocation } from '../router.ts'
import { RuleDialog } from '../ruleform.tsx'
import type { FilingRule, FilingRules } from '../types.ts'
import { ConfirmDialog, Empty, ErrorBox, FolderName, Link, Loading, Menu, Notice, PageHeader } from '../ui.tsx'
import FilingResults from './FilingResults.tsx'

/** How chiro finds the place of a new document, and how well it does. */
export default function Filing() {
  const { query } = useLocation()
  return query.get('tab') === 'results' ? <Results /> : <Rules />
}

/** The page around either view: its [actions] stand at the right of the title, its [notices] above the tabs. */
function View({ tab, actions, notices, children }: { tab: 'rules' | 'results'; actions?: ReactNode; notices?: ReactNode; children: ReactNode }) {
  const button = (name: 'rules' | 'results', label: string, to: string) => (
    <button type="button" role="tab" aria-selected={tab === name} className={tab === name ? 'tab active' : 'tab'} onClick={() => navigate(to)}>
      {label}
    </button>
  )
  return (
    <>
      <nav className="crumbs" aria-label="Where this is">
        <Link to="/inbox">Inbox</Link>
        <Icon name="chevronRight" size={14} />
      </nav>
      <PageHeader title="Filing" description="How chiro finds the place of a new document.">
        {actions}
      </PageHeader>
      {notices}
      <div className="tabs" role="tablist">
        {button('rules', 'Rules', FILING)}
        {button('results', 'Results', `${FILING}?tab=results`)}
      </div>
      {children}
    </>
  )
}

function Results() {
  return (
    <View tab="results">
      <FilingResults />
    </View>
  )
}

/** The owner's rules in their order, then what follows them. */
function Rules() {
  const loaded = useLoad(() => api.get<FilingRules>('/api/filing/rules'), [])
  const [editing, setEditing] = useState<FilingRule | null>(null)
  const [deleting, setDeleting] = useState<FilingRule | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const data = loaded.data

  /** Saves the list as [rules]: null when done, else what went wrong. */
  async function save(rules: FilingRule[]): Promise<string | null> {
    setNotice(null)
    try {
      await api.put('/api/filing/rules', { version: data!.version, rules })
      return null
    } catch (e) {
      return message(e)
    } finally {
      loaded.reload()
    }
  }

  async function move(from: number, by: number) {
    setBusy(true)
    setError(await save(movedRule(data!.rules, from, by)))
    setBusy(false)
  }

  const add = (
    <button type="button" className="primary" onClick={() => setEditing(emptyRule())}>
      <Icon name="plus" size={16} />
      Add a rule
    </button>
  )
  return (
    <View
      tab="rules"
      actions={data && !data.broken && data.rules.length > 0 && add}
      notices={
        <>
          {loaded.error && <ErrorBox error={loaded.error} onRetry={loaded.reload} />}
          {error && <ErrorBox error={error} onClose={() => setError(null)} />}
          {notice && <Notice kind="ok" onClose={() => setNotice(null)}>{notice}</Notice>}
        </>
      }
    >
      {!data && !loaded.error && <Loading />}
      {data?.broken && (
        <Notice kind="error">
          chiro can’t use filing.yaml: {data.broken}. No rule applies until it is corrected, and no new document goes to the cloud
          classifier.
        </Notice>
      )}
      {data && !data.broken && (
        <section className="panel">
          <h2>Your rules</h2>
          {data.rules.length === 0 ? (
            <Empty icon="inbox" action={add}>
              No rules yet. A rule says where certain letters always go.
            </Empty>
          ) : (
            <>
              <p className="muted">Checked first, from top to bottom. The first rule that fills in a field decides it. Tags add up.</p>
              <ol className="rule-list">
                {data.rules.map((rule, i) => (
                  <li key={rule.id ?? i} className="row rule-row">
                    <span className="rule-place muted">{i + 1}</span>
                    <div className="rule-main">
                      <strong>{rule.name}</strong>
                      <span className="muted">{inWords(rule, data.addedBy)}</span>
                    </div>
                    <div className="rule-sets">
                      {rule.folder ? (
                        <span className="rule-folder">
                          <FolderName path={rule.folder} tab />
                          {rule.local && <Icon name="lock" size={14} label="Its documents never go to the cloud classifier" />}
                        </span>
                      ) : (
                        rule.number && <span className="flag">Folder {rule.number} is gone</span>
                      )}
                      <span className="muted">{[rule.correspondent, rule.type, ...rule.tags].filter(Boolean).join(' · ')}</span>
                    </div>
                    <div className="rule-actions">
                      <button type="button" className="ghost" disabled={busy} aria-label={`Edit ${rule.name}`} onClick={() => setEditing(rule)}>
                        Edit
                      </button>
                      <Menu title={`More for ${rule.name}`} className="ghost icon-only" label={<Icon name="more" size={18} />} disabled={busy}>
                        <button type="button" className="menu-item" disabled={i === 0} onClick={() => void move(i, -1)}>
                          Move up
                        </button>
                        <button type="button" className="menu-item" disabled={i === data.rules.length - 1} onClick={() => void move(i, 1)}>
                          Move down
                        </button>
                        <button type="button" className="menu-item" onClick={() => setDeleting(rule)}>
                          Delete…
                        </button>
                      </Menu>
                    </div>
                  </li>
                ))}
              </ol>
            </>
          )}
        </section>
      )}
      {data && (
        <section className="panel">
          <h2>If no rule fits</h2>
          <ol className="rule-list">
            <li className="row rule-row">
              <span className="rule-place muted">1</span>
              <div className="rule-main">
                <strong>chiro on this server</strong>
                <span className="muted">Compares with the documents you have filed. Always on.</span>
              </div>
            </li>
            <li className="row rule-row">
              <span className="rule-place muted">2</span>
              <div className="rule-main">
                <strong>Cloud classifier</strong>
                <span className="muted">
                  {data.classifier
                    ? 'Sees file names and redacted excerpts, but nothing that your rules or chiro place in a folder closed to cloud clients. Fills in only what your rules leave open.'
                    : 'Off. Nothing leaves this server to find a folder.'}{' '}
                  <Link to="/clients">Clients</Link>
                </span>
              </div>
            </li>
          </ol>
        </section>
      )}
      {editing && (
        <RuleDialog
          rule={editing}
          onSaved={(name) => {
            setError(null)
            setNotice(`Saved the rule “${name}”. It holds for new documents.`)
            loaded.reload()
          }}
          onClose={() => setEditing(null)}
        />
      )}
      {deleting && (
        <ConfirmDialog
          title={`Delete the rule “${deleting.name}”?`}
          confirm="Delete"
          danger
          onConfirm={() => save(data!.rules.filter((r) => r !== deleting))}
          onClose={() => setDeleting(null)}
        >
          <p>Documents it helped to file stay where they are.</p>
        </ConfirmDialog>
      )}
    </View>
  )
}

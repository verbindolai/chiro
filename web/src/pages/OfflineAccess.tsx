import { useEffect, useRef, useState, type ReactNode } from 'react'
import { api, message } from '../api.ts'
import {
  currentInstallation, devicesPath, findDevice, forgetInstallation, offlineTiers, registeredDevices, saveDevice, startCopy, tierState,
  type Device, type Scope, type TierChoice,
} from '../deviceMirrors.ts'
import { bytes, count, formatDate, relative } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { browserDisk } from '../offlineDisk.ts'
import { adopt, sync, unlockCopy, useOffline } from '../offlineSession.ts'
import { readerBytes, readerInstalled } from '../offlineShell.ts'
import { prepareSample, type Sample } from '../offlineTest.ts'
import { CopyStatus, Removed, RemoveDevice, StorageNote, SyncProblem } from '../offlineview.tsx'
import { hasPendingShares, testRecord } from '../shared.ts'
import type { MirrorsView } from '../types.ts'
import { ActionBar, ConfirmButton, ErrorBox, FormPage, Link, Loading, Notice, PageHeader } from '../ui.tsx'
import { passkeyError, passkeysAvailable } from '../webauthn.ts'

type Preview = { documents: number; originals: number; originalBytes: number; unavailable: number }
type Choices = Pick<MirrorsView, 'areas'> & { tiers: TierChoice[] }
type Passkeys = Choices & { credential: string; rpId: string; passkeys: { credential: string; name: string }[] }

function Selection({ device, view }: { device: Device; view: Choices }) {
  const { areas, originals } = device.scope
  const { held, waiting, stopped } = tierState(view.tiers, device.scope)
  const names = (tiers: TierChoice[]) => tiers.map((t) => t.name).join(', ')
  return (
    <>
      <p>{areas.map((a) => view.areas.find((v) => v.number === a)?.folder ?? a).join(' · ')}</p>
      <p className="muted">{originals ? 'With files' : 'Catalog only, without files'} · {held.length ? names(held) : 'No tier'}</p>
      {stopped.length > 0 && <p>{names(stopped)}: no longer allowed offline. The device removes these documents at its next sync.</p>}
      {waiting.length > 0 && <p>{names(waiting)}: allowed offline now. To add these documents, choose Change selection on the device and save.</p>}
    </>
  )
}

/** What the device last reported. It says nothing about what the device holds since. */
function Synced({ device: { synced, scope } }: { device: Device }) {
  if (!synced) return <p>Not completely synced yet</p>
  return (
    <p title={formatDate(synced.at)}>
      {scope.originals ? `${count(synced.files, 'document')} (${bytes(synced.bytes)})` : count(synced.documents, 'catalog entry', 'catalog entries')} · Synced {relative(synced.at)}
    </p>
  )
}

/** Management works from any signed-in browser, even one without local storage. */
export function DeviceMirrors({ view }: { view: MirrorsView }) {
  const list = useLoad(registeredDevices, [])
  const local = useLoad(currentInstallation, [])
  const current = list.data && findDevice(local.data, list.data)
  const active = list.data?.devices.filter((d) => !d.retired)
  const retired = list.data?.devices.filter((d) => d.retired)
  async function retire(device: Device) {
    try {
      await api.post(devicesPath + '/' + device.id + '/retire', { version: device.version })
      list.reload()
      if (current?.id === device.id) await forgetInstallation(device.id)
    } catch (e) {
      return message(e)
    }
  }
  return (
    <section className="panel">
      <div className="section-head">
        <h2>Offline devices</h2>
        <Link to="/offline-access">Offline access on this device</Link>
      </div>
      {list.error ? <ErrorBox error={list.error} onRetry={list.reload} /> : !active ? <Loading /> :
        active.length === 0 ? <p className="muted">No devices registered.</p> : <>
          {active.map((device) => (
            <article key={device.id} className="surface offline-device">
              <div>
                <strong>{device.name}</strong> {current?.id === device.id && <span className="flag">This device</span>}
                <Selection device={device} view={view} />
                <Synced device={device} />
              </div>
              <ConfirmButton label="Retire" title={'Retire ' + device.name + '?'} confirm="Retire device" onConfirm={() => retire(device)}>
                <p>Stop future sync for this registration. This cannot erase offline copies remotely. The vault stays unchanged.</p>
              </ConfirmButton>
            </article>
          ))}
          <p className="setting-help">A device syncs while chiro is open and unlocked on it. Offline copies require a passkey. Anyone controlling the unlocked app, including an AI agent, can read what you see.</p>
        </>}
      {!!retired?.length && <details>
        <summary>Retired devices ({retired.length})</summary>
        {retired.map((d) => <p key={d.id}>{d.name} · Retired {formatDate(d.retired!)}</p>)}
      </details>}
    </section>
  )
}

async function checkDevice() {
  const problem = passkeysAvailable()
  if (problem) throw new Error(problem)
  if (!navigator.serviceWorker || !navigator.storage?.getDirectory || !navigator.locks || !window.BroadcastChannel || !window.caches
    || !('any' in AbortSignal) || !window.FileSystemFileHandle || !('createWritable' in FileSystemFileHandle.prototype)) {
    throw new Error('This browser cannot keep offline documents. You can still use chiro online.')
  }
  const [sample, local, head, shares, key, storage] = await Promise.all([
    testRecord<Sample>(), currentInstallation(), browserDisk.head(), hasPendingShares(), api.get<Passkeys>(devicesPath + '/test-passkey'),
    navigator.storage.estimate?.(),
  ])
  const free = storage?.quota == null || storage.usage == null ? undefined : Math.max(0, storage.quota - storage.usage)
  const size = await readerInstalled() ? 0 : await readerBytes()
  const preferred = [local?.credential, sample?.credential, key.credential].find((id) => key.passkeys.some((p) => p.credential === id))
  return { sample, local, stored: !!local && head?.id === local.id, shares, key, free, size, preferred }
}

/** A name to start from; the owner may change it. */
function deviceName() {
  const agent = navigator.userAgent
  const kinds: [RegExp, string][] = [
    [/iPhone/, 'iPhone'], [/iPad/, 'iPad'], [/Android.*Mobile/, 'Android phone'], [/Android/, 'Android tablet'],
    [/Mac OS X/, 'Mac'], [/Windows/, 'Windows PC'], [/CrOS/, 'Chromebook'], [/Linux/, 'Linux computer'],
  ]
  return kinds.find(([pattern]) => pattern.test(agent))?.[1] ?? 'This device'
}

export default function OfflineAccess() {
  const check = useLoad(checkDevice, [])
  const devices = useLoad(registeredDevices, [])
  const state = useOffline()
  const [mode, setMode] = useState<'home' | 'setup' | 'test'>('home')
  const [selected, setSelected] = useState<string>()
  const [error, setError] = useState('')
  const [removed, setRemoved] = useState<boolean>()
  const [busy, run] = useFlight()
  const data = check.data
  const local = data?.local
  const device = devices.data && findDevice(local, devices.data)
  const choices = data?.key.passkeys ?? []
  const index = choices.findIndex((p) => p.credential === (selected ?? data?.preferred))
  const choice = choices[index]
  const low = data && data.free != null && data.free < data.size

  function refresh() {
    check.reload()
    devices.reload()
    setMode('home')
    setError('')
  }

  // A sync that ended or a retirement changes what this page says about the device.
  const before = useRef(state.syncing)
  const { reload: recheck } = check
  const { reload: relist } = devices
  const retired = !!device?.retired
  useEffect(() => {
    if (retired || (before.current && !state.syncing)) {
      recheck()
      if (!retired) relist()
    }
    before.current = state.syncing
  }, [state.syncing, retired]) // oxlint-disable-line react-hooks/exhaustive-deps

  /** Runs what a button asks for; a refusal stands on the page. */
  function act(action: () => Promise<void>) {
    setError('')
    void run(() => action().catch((e: unknown) => setError(passkeyError(e))))
  }

  function save(name: string, scope: Scope) {
    if (!choice) return
    act(async () => {
      void navigator.storage.persist?.().catch(() => false)
      try {
        const copy = await saveDevice(name, scope, device ? local!.credential : choice.credential, device)
        await adopt(copy)
      } catch (e) {
        // The registration may have reached the server although this ended: the page then goes on from there.
        if (!local && await currentInstallation().catch(() => undefined)) {
          refresh()
        }
        throw e
      }
      refresh()
    })
  }

  // Passkeys differ in what they can do offline, so there is a choice, but it is rarely needed.
  const passkey = choices.length > 0 && !(mode === 'setup' && device) && (
    <details open={!!error || undefined}>
      <summary>Unlock with: {choice?.name}</summary>
      <div className="setting-field">
        <label htmlFor="offline-passkey">Passkey</label>
        <select id="offline-passkey" disabled={busy || choices.length < 2} value={index} onChange={(e) => {
          setSelected(choices[Number(e.target.value)].credential)
          setError('')
        }}>
          {choices.map((p, i) => <option key={p.credential} value={i}>{p.name}{data?.sample?.credential === p.credential ? ' (sample ticket)' : ''}</option>)}
        </select>
        <p className="setting-help">Not every passkey works offline. If this one does not, <Link to="/passkeys">add one with another provider</Link>.</p>
      </div>
    </details>
  )
  const cancel = <button type="button" className="ghost" disabled={busy} onClick={refresh}>Cancel</button>
  const blocked = data?.shares || low || !choice
  return (
    <FormPage header={<PageHeader title="Offline access" description="Keep chosen documents on this device, encrypted, and open them without a connection." />}>
      {removed !== undefined && <Removed told={removed} />}
      {check.error && !data ? <ErrorBox error={check.error} onRetry={refresh} /> : !data || (devices.loading && !devices.data) ? <Loading what="Checking this device" /> : <>
        {data.shares && <Notice kind="warn"><span>Add or discard <Link to="/inbox/shared">pending shares</Link> before setting up offline access.</span></Notice>}
        {low && <Notice kind="warn">Free at least {bytes(data.size)} on this device first.</Notice>}
        {mode === 'home' ? <>
          <section className="panel">
            <h2>{device && !device.retired ? device.name : 'This device'}</h2>
            {devices.error && !devices.data ? <ErrorBox error={devices.error} onRetry={refresh} /> : local && (!device || device.retired) ? <>
              <p>{device?.retired ? 'This device was retired. Its offline documents are removed.' : 'The server does not know this device any more. Check that this is the right vault. To start over, remove what is stored here and set the device up again.'}</p>
              <ConfirmButton label="Remove and start over" confirm="Remove" title="Remove offline documents?" danger onConfirm={() => forgetInstallation(local.id).then(refresh, message)}>
                <p>This deletes the offline documents and their key from this device. Your archive on the server stays unchanged.</p>
              </ConfirmButton>
            </> : device ? <>
              <Selection device={device} view={data.key} />
              {state.catalog ? <CopyStatus state={state} /> : <>
                {!data.stored ? <p role="status">{device.synced ? 'The browser cleared the documents of this device. Download them again.' : 'Nothing is downloaded yet.'}</p>
                  : <div role="status"><Synced device={device} /></div>}
                <SyncProblem problem={state.problem} />
              </>}
              <StorageNote />
              <ActionBar start={<RemoveDevice onRemoved={(told) => { setRemoved(told); refresh() }} />}>
                <button type="button" disabled={busy || state.syncing} onClick={() => setMode('setup')}>Change selection</button>
                {data.stored && <button type="button" disabled={busy || state.syncing} onClick={() => (state.catalog ? void sync() : act(unlockCopy))}>
                  {state.syncing ? 'Syncing…' : 'Sync now'}
                </button>}
                {data.stored ? <a className="button primary" href="/offline">Open offline documents</a>
                  : <button type="button" className="primary" disabled={busy || !!blocked} onClick={() => act(async () => {
                    await adopt(await startCopy(data.key.rpId))
                    check.reload()
                  })}>Download now</button>}
              </ActionBar>
              <p className="setting-help">Syncs while chiro is open and unlocked here. Sharing files to chiro from other apps is paused on this device; add them in the Inbox. <Link to="/mirrors">All devices</Link></p>
            </> : <>
              <p>For travel, or when your server is off: choose areas once, and chiro keeps their documents here.</p>
              <button type="button" className="primary" disabled={!!blocked} onClick={() => { setRemoved(undefined); setMode('setup') }}>Set up this device</button>
            </>}
          </section>
          {(!device || data.sample) && <details>
            <summary>Test this device first</summary>
            {data.sample ? <p><a href="/offline">Open or remove the sample ticket</a></p> : <>
              <p>Not sure whether your passkey works offline? Store a made-up ticket and open it in airplane mode. No documents involved.</p>
              <button type="button" disabled={!!blocked} onClick={() => setMode('test')}>Try a sample PDF</button>
            </>}
          </details>}
        </> : mode === 'test' ? <section className="panel mirror-editor">
          <h2>Sample ticket</h2>
          <p>Stores the reader{data.size > 0 && ` (${bytes(data.size)})`} and one encrypted, made-up ticket. Sharing files to chiro from other apps pauses until you remove it.</p>
          {passkey}
          <ActionBar start={cancel}>
            <button type="button" className="primary" disabled={busy || !!blocked} onClick={() => act(async () => {
              await prepareSample({ rpId: data.key.rpId, credential: choice.credential })
              window.location.assign('/offline')
            })}>{busy ? 'Preparing…' : 'Prepare sample'}</button>
          </ActionBar>
        </section> : <Setup view={data.key} device={device} busy={busy} blocked={!!blocked} submit={save} free={data.free} cancel={cancel} passkey={passkey} />}
        {error && <ErrorBox error={error} />}
      </>}
    </FormPage>
  )
}

function Setup({ view, device, busy, blocked, submit, free, cancel, passkey }: {
  view: Choices; device?: Device; busy: boolean; blocked: boolean; free?: number; cancel: ReactNode; passkey: ReactNode
  submit: (name: string, scope: Scope) => void
}) {
  const [name, setName] = useState(() => device?.name ?? deviceName())
  const [scope, setScope] = useState<Scope>(() => {
    const offered = offlineTiers(view.tiers, view.tiers.at(-1)?.id ?? '')
    const before = device && offlineTiers(view.tiers, device.scope.tierLimit).at(-1)
    const tierLimit = (before ?? offered[0])?.id ?? ''
    return { areas: [], originals: true, ...device?.scope, tierLimit, tiers: offlineTiers(view.tiers, tierLimit).map((t) => t.id) }
  })
  const [preview, setPreview] = useState<{ scope: Scope; result?: Preview; error?: string }>()
  const { areas, tierLimit, originals } = scope
  const current = preview?.scope === scope ? preview : undefined
  const estimate = current?.result
  const valid = areas.length > 0 && !!tierLimit
  const skipped = view.tiers.slice(0, view.tiers.findIndex((t) => t.id === tierLimit)).filter((t) => t.offline === false)
  useEffect(() => {
    if (!valid) return
    let live = true
    const timer = setTimeout(() => {
      api.post<Preview>(devicesPath + '/preview', scope).then(
        (result) => { if (live) setPreview({ scope, result }) },
        (e) => { if (live) setPreview({ scope, error: message(e) }) },
      )
    }, 350)
    return () => { live = false; clearTimeout(timer) }
  }, [scope, valid])
  return (
    <section className="panel mirror-editor">
      <h2>{device ? 'Change selection' : 'Set up this device'}</h2>
      <fieldset className="settings-group" disabled={busy}>
        <fieldset className="settings-group">
          <legend>Which areas do you need offline?</legend>
          <ul className="mirror-areas offline-areas">
            {view.areas.map(({ number, folder }) => (
              <li key={folder}><label className="check">
                <input type="checkbox" checked={areas.includes(number)} onChange={(e) => setScope({
                  ...scope, areas: e.target.checked ? [...areas, number] : areas.filter((a) => a !== number),
                })} />
                {folder}
              </label></li>
            ))}
          </ul>
        </fieldset>
        <div className="setting-field">
          <label htmlFor="offline-tier">Include up to</label>
          <select id="offline-tier" value={tierLimit} onChange={(e) => setScope({
            ...scope, tierLimit: e.target.value, tiers: offlineTiers(view.tiers, e.target.value).map((t) => t.id),
          })}>
            {offlineTiers(view.tiers, view.tiers.at(-1)?.id ?? '').map((tier) => <option key={tier.id} value={tier.id}>{tier.name}</option>)}
          </select>
          <p className="setting-help">{skipped.length > 0 && `Without ${skipped.map((t) => t.name).join(', ')}: not allowed offline. `}Which tiers may be kept offline is set under <Link to="/policies">Policies</Link>.</p>
        </div>
        <label className="check">
          <input type="checkbox" checked={originals} onChange={(e) => setScope({ ...scope, originals: e.target.checked })} />
          Keep the files here too
        </label>
        <p className="setting-help">{originals ? 'Documents open without a connection, in full, also those AI clients only see redacted.' : 'Only titles and details are stored here. Opening a document needs a connection.'}</p>
        <div className="setting-field">
          <label htmlFor="offline-name">Device name</label>
          <input id="offline-name" placeholder="e.g. Travel phone" autoComplete="off" maxLength={60} value={name} onChange={(e) => setName(e.target.value)} />
        </div>
      </fieldset>
      <div className="surface" role="status">
        {!tierLimit ? 'No tier is allowed offline. Allow one under Policies.' : !valid ? 'Choose at least one area.' :
          current?.error ? <ErrorBox error={current.error} onRetry={() => setScope({ ...scope })} /> :
          !estimate ? 'Estimating…' : <>
            <strong>{count(estimate.documents, 'document')}</strong>
            {originals && <> · {bytes(estimate.originalBytes)}</>}
            {free != null && <span className="muted"> · {bytes(free)} free on this device</span>}
            {estimate.unavailable > 0 && <p className="muted">{count(estimate.unavailable, 'more document')} cannot be kept offline: in quarantine, damaged or without an ID.</p>}
            {free != null && estimate.originalBytes > free && <p>These files exceed the space available. Choose fewer areas.</p>}
          </>}
      </div>
      {passkey}
      <p className="setting-help">Stored encrypted; only your passkey opens it. An AI agent that controls your unlocked browser sees what you see. Sharing files to chiro from other apps pauses on this device; add them in the Inbox.</p>
      <ActionBar start={cancel}>
        <button type="button" className="primary" disabled={busy || blocked || !name.trim() || !estimate || (free != null && estimate.originalBytes > free)} onClick={() => submit(name.trim(), scope)}>
          {busy ? 'Confirm with your passkey…' : device ? 'Save selection' : 'Download to this device'}
        </button>
      </ActionBar>
    </section>
  )
}

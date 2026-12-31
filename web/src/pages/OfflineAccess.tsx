import { useEffect, useRef, useState, type ReactNode } from 'react'
import { api, message } from '../api.ts'
import {
  currentInstallation, devicesPath, findDevice, forgetInstallation, offlineTiers, registeredDevices, saveDevice, startCopy, tierState,
  type Device, type Scope, type TierChoice,
} from '../deviceMirrors.ts'
import { GUIDE } from '../docs.ts'
import { bytes, count, formatDate, relative } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { browserDisk } from '../offlineDisk.ts'
import { lostCopy, requireProtection } from '../offlineKept.ts'
import { adopt, sync, unlockCopy, useOffline } from '../offlineSession.ts'
import { readerBytes, readerInstalled } from '../offlineShell.ts'
import { prepareSample, type Sample } from '../offlineTest.ts'
import { CopyStatus, LockedSync, Removed, RemoveDevice, StorageNote, SyncProblem } from '../offlineview.tsx'
import { hasPendingShares, testRecord } from '../shared.ts'
import type { MirrorsView } from '../types.ts'
import { MirrorLine, RetiredToggle } from '../mirrorline.tsx'
import { ActionBar, ConfirmButton, Empty, ErrorBox, FoldRow, FormPage, Link, Loading, Notice, PageHeader } from '../ui.tsx'
import { passkeyError, passkeysAvailable } from '../webauthn.ts'

type Preview = { documents: number; originals: number; originalBytes: number; unavailable: number; encrypted: number }
type Choices = Pick<MirrorsView, 'areas'> & { tiers: TierChoice[] }
type Passkeys = Choices & { credential: string; rpId: string; passkeys: { credential: string; name: string; unlocks: boolean }[] }

function Selection({ device, view }: { device: Device; view: Choices }) {
  const { areas, originals } = device.scope
  const { held, waiting, stopped } = tierState(view.tiers, device.scope)
  const names = (tiers: TierChoice[]) => tiers.map((t) => t.name).join(', ')
  return (
    <>
      <p>{areas.map((a) => view.areas.find((v) => v.number === a)?.folder ?? a).join(' · ')}</p>
      <p className="muted">{originals ? 'Files and details' : 'Only titles and details'} · {held.length ? names(held) : 'No tier'}</p>
      {stopped.length > 0 && <p>{names(stopped)}: no longer allowed offline. The next sync removes these documents.</p>}
      {waiting.length > 0 && <p>{names(waiting)}: allowed offline again. Save the selection on the device to add these documents.</p>}
    </>
  )
}

/** What the device last reported. It says nothing about what the device holds since. */
function Synced({ device: { synced, scope } }: { device: Device }) {
  if (!synced) return <p>Not fully synced yet</p>
  return (
    <p title={formatDate(synced.at)}>
      {scope.originals ? `${count(synced.files, 'document')} (${bytes(synced.bytes)})` : count(synced.documents, 'catalog entry', 'catalog entries')} · Synced {relative(synced.at)}
    </p>
  )
}

const tierNames = (tiers: TierChoice[]) => tiers.map((t) => t.name).join(', ')

/** What a device's selection holds, in a few words. */
function carried(device: Device, view: Choices): string {
  const { held } = tierState(view.tiers, device.scope)
  const areas = view.areas.every((a) => device.scope.areas.includes(a.number))
  const tiers = held.length === view.tiers.length
  if (areas && tiers) return 'Everything'
  const where = areas ? 'All areas' : device.scope.areas.map((a) => view.areas.find((v) => v.number === a)?.folder ?? a).join(', ')
  if (tiers) return where
  return `${where}, ${held.length ? `only ${tierNames(held)}` : 'no tier'}`
}

/** A device's tiers that changed since its owner confirmed the selection. */
function TierChanges({ device, view }: { device: Device; view: Choices }) {
  const { waiting, stopped } = tierState(view.tiers, device.scope)
  if (stopped.length === 0 && waiting.length === 0) return null
  return (
    <Notice kind="warn">
      {stopped.length > 0 && <span>{tierNames(stopped)}: no longer allowed offline. The next sync removes these documents.</span>}
      {waiting.length > 0 && <span>{tierNames(waiting)}: allowed offline again. Save the selection on the device to add these documents.</span>}
    </Notice>
  )
}

/** Its browser deleted the documents, or may. */
function Kept({ device: { lost, kept } }: { device: Device }) {
  if (lost) return <Notice kind="warn">The browser on this device deleted the offline documents. The device noticed {relative(lost)}. Set it up again there, or retire it here.</Notice>
  if (kept === false) return <Notice kind="warn">The browser on this device may delete the offline documents when space runs low. Install chiro there as an app and unlock them again.</Notice>
  return null
}

/** Management works from any signed-in browser, even one without local storage. */
export function DeviceMirrors({ view }: { view: MirrorsView }) {
  const list = useLoad(registeredDevices, [])
  const local = useLoad(currentInstallation, [])
  const current = list.data && findDevice(local.data, list.data)
  const active = list.data?.devices.filter((d) => !d.retired)
  const retired = list.data?.devices.filter((d) => d.retired) ?? []
  const [showRetired, setShowRetired] = useState(false)
  const choices = { areas: view.areas, tiers: view.offlineTiers }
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
    <section className="panel" aria-labelledby="device-mirrors">
      <div className="section-head">
        <h2 id="device-mirrors">Devices</h2>
        <RetiredToggle count={retired.length} shown={showRetired} onToggle={() => setShowRetired(!showRetired)} />
      </div>
      {list.error && <ErrorBox error={list.error} onRetry={list.reload} />}
      {!list.error && !active && <Loading />}
      {active?.length === 0 && (
        <Empty icon="phone" action={<Link to="/offline-access">Set up this device</Link>}>
          No devices yet.
        </Empty>
      )}
      <ul className="fold-list">
        {active?.map((device) => {
          // What the device last reported. It says nothing about what the device holds since.
          const { scope, synced, lost } = device
          return (
            <FoldRow
              key={device.id}
              icon="phone"
              name={device.name}
              notice={<><Kept device={device} /><TierChanges device={device} view={choices} /></>}
              main={
                <MirrorLine
                  name={device.name}
                  flag={current?.id === device.id ? 'This device' : undefined}
                  what={carried(device, choices)}
                  holds={synced && !lost ? count(scope.originals ? synced.files : synced.documents, 'document') : ''}
                  dot={lost ? 'dot-warn' : synced ? 'dot-ok' : 'dot-busy'}
                  state={lost ? 'Documents deleted' : synced ? relative(synced.at) : 'Not fully synced yet'}
                />
              }
            >
              <dl className="facts">
                <dt>Keeps</dt>
                <dd>
                  {scope.originals ? 'Files and details' : 'Only titles and details'}
                  {synced && scope.originals && `, ${bytes(synced.bytes)}`}
                </dd>
                <dt>Areas</dt>
                <dd>{scope.areas.map((a) => view.areas.find((v) => v.number === a)?.folder ?? a).join(', ')}</dd>
                <dt>Tiers</dt>
                <dd>{tierNames(tierState(choices.tiers, scope).held) || 'None'}</dd>
                {synced && (
                  <>
                    <dt>Synced</dt>
                    <dd>{formatDate(synced.at)}</dd>
                  </>
                )}
              </dl>
              <ActionBar>
                <ConfirmButton label="Retire" title={'Retire ' + device.name + '?'} confirm="Retire device" onConfirm={() => retire(device)}>
                  <p>The device stops syncing and deletes its documents the next time it reaches chiro. While it stays offline, they remain on it.</p>
                </ConfirmButton>
              </ActionBar>
            </FoldRow>
          )
        })}
        {showRetired &&
          retired.map((d) => (
            <FoldRow
              key={d.id}
              icon="phone"
              name={d.name}
              main={<MirrorLine name={d.name} what={carried(d, choices)} holds="" dot="" state={`Retired ${formatDate(d.retired!)}`} />}
            />
          ))}
      </ul>
    </section>
  )
}

async function checkDevice() {
  const problem = passkeysAvailable()
  if (problem) throw new Error(problem)
  if (!navigator.serviceWorker || !navigator.storage?.getDirectory || !navigator.locks || !window.BroadcastChannel || !window.caches
    || !('any' in AbortSignal) || !window.FileSystemFileHandle || !('createWritable' in FileSystemFileHandle.prototype)) {
    throw new Error('This browser can’t store documents offline. You can still use chiro online.')
  }
  const [sample, local, head, shares, key, storage] = await Promise.all([
    testRecord<Sample>(), currentInstallation(), browserDisk.head(), hasPendingShares(), api.get<Passkeys>(devicesPath + '/test-passkey'),
    navigator.storage.estimate?.(),
  ])
  const free = storage?.quota == null || storage.usage == null ? undefined : Math.max(0, storage.quota - storage.usage)
  const lost = local ? undefined : await lostCopy()
  const size = await readerInstalled() ? 0 : await readerBytes()
  const preferred = [local?.credential, sample?.credential, key.credential].find((id) => key.passkeys.some((p) => p.credential === id))
  return { sample, local, lost, stored: !!local && head?.id === local.id, shares: shares && !local, key, free, size, preferred }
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
  // What this browser was before it deleted everything: the new setup starts from it and takes its place.
  const before = data?.lost?.vault === devices.data?.vault ? devices.data?.devices.find((d) => d.id === data?.lost?.id && !d.retired) : undefined
  // With all of chiro's data cleared this browser remembers nothing: only the owner can tell which device it was.
  const others = local || data?.lost ? [] : devices.data?.devices.filter((d) => !d.retired) ?? []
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
  const wasSyncing = useRef(state.syncing)
  const { reload: recheck } = check
  const { reload: relist } = devices
  const retired = !!device?.retired
  useEffect(() => {
    if (retired || (wasSyncing.current && !state.syncing)) {
      recheck()
      if (!retired) relist()
    }
    wasSyncing.current = state.syncing
  }, [state.syncing, retired]) // oxlint-disable-line react-hooks/exhaustive-deps

  /** Runs what a button asks for; a refusal stands on the page. */
  function act(action: () => Promise<void>) {
    setError('')
    void run(() => action().catch((e: unknown) => setError(passkeyError(e))))
  }

  function save(name: string, scope: Scope) {
    if (!choice) return
    act(async () => {
      if (!data?.stored) await requireProtection()
      try {
        const copy = await saveDevice(name, scope, device ? local!.credential : choice.credential, device)
        await adopt(copy)
        // Its entry goes only now that this one stands; one that stays can be retired under Mirrors.
        if (before) await api.post(`${devicesPath}/${before.id}/retire`, { version: before.version }).catch(() => undefined)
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
        <p className="setting-help">If this one doesn’t work offline, <Link to="/passkeys">add one from another provider</Link>.</p>
      </div>
    </details>
  )
  const cancel = <button type="button" className="ghost" disabled={busy} onClick={refresh}>Cancel</button>
  const blocked = data?.shares || low || !choice
  return (
    <FormPage header={<PageHeader title="Offline access" description="Open your documents on this device without a connection." docs={GUIDE.deviceMirrors} />}>
      {removed !== undefined && <Removed told={removed} onClose={() => setRemoved(undefined)} />}
      {check.error && !data ? <ErrorBox error={check.error} onRetry={refresh} /> : !data || (devices.loading && !devices.data) ? <Loading what="Checking this device" /> : <>
        {data.shares && <Notice kind="warn"><span>Some files you shared to chiro are still waiting. <Link to="/inbox/shared">Add or discard them</Link> first.</span></Notice>}
        {low && <Notice kind="warn">This device needs at least {bytes(data.size)} of free space.</Notice>}
        {mode === 'home' ? <>
          <section className="panel">
            <h2>{device && !device.retired ? device.name : 'This device'}</h2>
            {devices.error && !devices.data ? <ErrorBox error={devices.error} onRetry={refresh} /> : local && (!device || device.retired) ? <>
              <p>{device?.retired ? 'This device was retired, so its offline documents were removed.' : 'The server doesn’t know this device anymore. Check that you opened the right chiro. If so, remove the documents here and set the device up again.'}</p>
              <ConfirmButton label="Remove and start over" confirm="Remove" title="Remove offline documents?" danger onConfirm={() => forgetInstallation(local.id).then(refresh, message)}>
                <p>This deletes the offline documents and their key from this device. Your vault doesn’t change.</p>
              </ConfirmButton>
            </> : device ? <>
              <Selection device={device} view={data.key} />
              {state.catalog ? <CopyStatus state={state} /> : state.syncing ? <LockedSync state={state} /> : <>
                {!data.stored ? <p role="status">{device.synced ? 'The browser deleted the documents on this device. You can download them again.' : 'Nothing is downloaded yet.'}</p>
                  : <div role="status"><Synced device={device} /></div>}
                <SyncProblem problem={state.problem} />
              </>}
              {data.stored && <StorageNote state={state} />}
              <ActionBar start={<RemoveDevice onRemoved={(told) => { setRemoved(told); refresh() }} />}>
                <button type="button" disabled={busy || state.syncing} onClick={() => setMode('setup')}>Change selection</button>
                {data.stored && <button type="button" disabled={busy || state.syncing} onClick={() => (state.catalog ? void sync() : act(unlockCopy))}>
                  {state.syncing ? 'Syncing…' : 'Sync now'}
                </button>}
                {data.stored ? <a className="button primary" href="/offline">Open offline documents</a>
                  : <button type="button" className="primary" disabled={busy || !!blocked} onClick={() => act(async () => {
                    await requireProtection()
                    await adopt(await startCopy(data.key.rpId))
                    check.reload()
                  })}>Download now</button>}
              </ActionBar>
              <p className="setting-help"><Link to="/mirrors">All devices</Link></p>
            </> : <>
              {data.lost && <Notice kind="warn"><span><strong>The browser deleted the offline documents on this device.</strong> Your vault didn’t change.</span></Notice>}
              <button type="button" className="primary" disabled={busy || !!blocked} onClick={() => act(async () => {
                await requireProtection()
                setRemoved(undefined)
                setMode('setup')
              })}>{data.lost ? 'Set up again' : 'Set up this device'}</button>
              {others.length > 0 && <p className="setting-help">
                Already set up: {others.map((d) => d.name + (d.synced ? ` (synced ${relative(d.synced.at)})` : '')).join(', ')}. If one of them was this device, its browser data was cleared. Set it up again and retire the old entry under <Link to="/mirrors">Mirrors</Link>.
              </p>}
            </>}
          </section>
          {(!device || data.sample) && <details>
            <summary>Test this device first</summary>
            {data.sample ? <p><a href="/offline">Open or remove the sample ticket</a></p> : <>
              <p>Store a sample ticket here and open it in airplane mode.</p>
              <button type="button" disabled={!!blocked} onClick={() => setMode('test')}>Try a sample PDF</button>
            </>}
          </details>}
        </> : mode === 'test' ? <section className="panel mirror-editor">
          <h2>Sample ticket</h2>
          <p>This stores a sample PDF{data.size > 0 && ` and the reader (${bytes(data.size)})`} on this device.</p>
          {passkey}
          <ActionBar start={cancel}>
            <button type="button" className="primary" disabled={busy || !!blocked} onClick={() => act(async () => {
              await prepareSample({ rpId: data.key.rpId, credential: choice.credential })
              window.location.assign('/offline')
            })}>{busy ? 'Preparing…' : 'Prepare sample'}</button>
          </ActionBar>
        </section> : <Setup view={data.key} device={device} before={before} busy={busy} blocked={!!blocked} submit={save} free={data.free} cancel={cancel} passkey={passkey}
          unlocks={!!choices.find((p) => p.credential === (device ? local?.credential : choice?.credential))?.unlocks} />}
        {error && <ErrorBox error={error} onClose={() => setError('')} />}
      </>}
    </FormPage>
  )
}

function Setup({ view, device, before, busy, blocked, submit, free, cancel, passkey, unlocks }: {
  /** The passkey opens encrypted documents too. */
  unlocks: boolean
  /** The device this one takes the place of: its name and selection to start from. */
  before?: Device
  view: Choices; device?: Device; busy: boolean; blocked: boolean; free?: number; cancel: ReactNode; passkey: ReactNode
  submit: (name: string, scope: Scope) => void
}) {
  const [name, setName] = useState(() => (device ?? before)?.name ?? deviceName())
  const [scope, setScope] = useState<Scope>(() => {
    const offered = offlineTiers(view.tiers, view.tiers.at(-1)?.id ?? '')
    const last = (device ?? before)?.scope
    const limit = last && offlineTiers(view.tiers, last.tierLimit).at(-1)
    const tierLimit = (limit ?? offered[0])?.id ?? ''
    return { areas: [], originals: true, ...last, tierLimit, tiers: offlineTiers(view.tiers, tierLimit).map((t) => t.id) }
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
          {skipped.length > 0 && <p className="setting-help">{skipped.map((t) => t.name).join(', ')} {skipped.length > 1 ? 'are' : 'is'} not allowed offline under <Link to="/policies">Policies</Link>.</p>}
        </div>
        <fieldset className="settings-group">
          <legend>What should this device store?</legend>
          <label className="check">
            <input type="radio" name="offline-originals" checked={originals} onChange={() => setScope({ ...scope, originals: true })} />
            Files and details
          </label>
          <label className="check">
            <input type="radio" name="offline-originals" checked={!originals} onChange={() => setScope({ ...scope, originals: false })} />
            Only titles and details
          </label>
        </fieldset>
        {!originals && <p className="setting-help">You need a connection to open a document.</p>}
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
            {estimate.unavailable > 0 && <p className="muted">{count(estimate.unavailable, 'more document')} can’t be stored offline, because of quarantine, damage or a missing ID.</p>}
            {originals && estimate.encrypted > 0 && !unlocks && <p>Your passkey can’t open {count(estimate.encrypted, 'encrypted document')} yet. Allow it under <Link to="/encryption">Encryption</Link>.</p>}
            {free != null && estimate.originalBytes > free && <p>There is not enough space for these files. Choose fewer areas.</p>}
          </>}
      </div>
      {passkey}
      <ActionBar start={cancel}>
        <button type="button" className="primary" disabled={busy || blocked || !name.trim() || !estimate || (free != null && estimate.originalBytes > free)} onClick={() => submit(name.trim(), scope)}>
          {busy ? 'Confirm with your passkey…' : device ? 'Save selection' : 'Download to this device'}
        </button>
      </ActionBar>
    </section>
  )
}

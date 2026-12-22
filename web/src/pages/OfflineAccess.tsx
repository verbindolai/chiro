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
import { adopt, sync, unlockCopy, useOffline } from '../offlineSession.ts'
import { readerBytes, readerInstalled } from '../offlineShell.ts'
import { prepareSample, type Sample } from '../offlineTest.ts'
import { CopyStatus, Removed, RemoveDevice, StorageNote, SyncProblem } from '../offlineview.tsx'
import { hasPendingShares, testRecord } from '../shared.ts'
import type { MirrorsView } from '../types.ts'
import { ActionBar, ConfirmButton, DocsLink, ErrorBox, FormPage, Link, Loading, Notice, PageHeader } from '../ui.tsx'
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
      <p className="muted">{originals ? 'With files' : 'Only titles and details'} · {held.length ? names(held) : 'No tier'}</p>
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
                <Selection device={device} view={{ areas: view.areas, tiers: view.offlineTiers }} />
                <Synced device={device} />
              </div>
              <ConfirmButton label="Retire" title={'Retire ' + device.name + '?'} confirm="Retire device" onConfirm={() => retire(device)}>
                <p>The device stops syncing and deletes its documents the next time it reaches chiro. While it stays offline, they remain on it.</p>
              </ConfirmButton>
            </article>
          ))}
          <p className="setting-help">A device only syncs while chiro is open and unlocked on it. <DocsLink to={GUIDE.deviceMirrors} /></p>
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
    throw new Error('This browser can’t store documents offline. You can still use chiro online.')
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
        <p className="setting-help">Not every passkey works offline. If this one doesn’t, <Link to="/passkeys">add one from another provider</Link>.</p>
      </div>
    </details>
  )
  const cancel = <button type="button" className="ghost" disabled={busy} onClick={refresh}>Cancel</button>
  const blocked = data?.shares || low || !choice
  return (
    <FormPage header={<PageHeader title="Offline access" description="Open your documents on this device without a connection." docs={GUIDE.deviceMirrors} />}>
      {removed !== undefined && <Removed told={removed} />}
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
              {state.catalog ? <CopyStatus state={state} /> : <>
                {!data.stored ? <p role="status">{device.synced ? 'The browser deleted the documents on this device. You can download them again.' : 'Nothing is downloaded yet.'}</p>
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
              <p className="setting-help">The documents only sync while chiro is open and unlocked. You can’t share files from other apps to chiro on this device, but you can add them in the Inbox. <Link to="/mirrors">All devices</Link></p>
            </> : <>
              <p>You choose the areas, and chiro stores their documents here, encrypted. This is useful when you travel or your server is off.</p>
              <button type="button" className="primary" disabled={!!blocked} onClick={() => { setRemoved(undefined); setMode('setup') }}>Set up this device</button>
            </>}
          </section>
          {(!device || data.sample) && <details>
            <summary>Test this device first</summary>
            {data.sample ? <p><a href="/offline">Open or remove the sample ticket</a></p> : <>
              <p>Not every passkey works offline. To find out, you can store a sample ticket here and open it in airplane mode.</p>
              <button type="button" disabled={!!blocked} onClick={() => setMode('test')}>Try a sample PDF</button>
            </>}
          </details>}
        </> : mode === 'test' ? <section className="panel mirror-editor">
          <h2>Sample ticket</h2>
          <p>This stores a sample PDF{data.size > 0 && ` and the reader (${bytes(data.size)})`} on this device. Until you remove it, you can’t share files from other apps to chiro here.</p>
          {passkey}
          <ActionBar start={cancel}>
            <button type="button" className="primary" disabled={busy || !!blocked} onClick={() => act(async () => {
              await prepareSample({ rpId: data.key.rpId, credential: choice.credential })
              window.location.assign('/offline')
            })}>{busy ? 'Preparing…' : 'Prepare sample'}</button>
          </ActionBar>
        </section> : <Setup view={data.key} device={device} busy={busy} blocked={!!blocked} submit={save} free={data.free} cancel={cancel} passkey={passkey}
          unlocks={!!choices.find((p) => p.credential === (device ? local?.credential : choice?.credential))?.unlocks} />}
        {error && <ErrorBox error={error} />}
      </>}
    </FormPage>
  )
}

function Setup({ view, device, busy, blocked, submit, free, cancel, passkey, unlocks }: {
  /** The passkey opens encrypted documents too. */
  unlocks: boolean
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
          <p className="setting-help">{skipped.length > 0 && `${skipped.map((t) => t.name).join(', ')} ${skipped.length > 1 ? 'are' : 'is'} not allowed offline. `}You choose the tiers under <Link to="/policies">Policies</Link>.</p>
        </div>
        <label className="check">
          <input type="checkbox" checked={originals} onChange={(e) => setScope({ ...scope, originals: e.target.checked })} />
          Store the files too
        </label>
        <p className="setting-help">{originals ? 'You can open the documents without a connection. They are the originals, not redacted.' : 'Only titles and details are stored here. You need a connection to open a document.'}</p>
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
            {originals && estimate.encrypted > 0 && <p className="muted">{count(estimate.encrypted, 'document')} {estimate.encrypted === 1 ? 'is' : 'are'} encrypted. {unlocks
              ? 'You unlock each one with your passkey when you open it.'
              : <>Your passkey can’t open {estimate.encrypted === 1 ? 'it' : 'them'} yet. Allow it under <Link to="/encryption">Encryption</Link>.</>}</p>}
            {free != null && estimate.originalBytes > free && <p>There is not enough space for these files. Choose fewer areas.</p>}
          </>}
      </div>
      {passkey}
      <p className="setting-help">The documents are encrypted, and you open them with your passkey. While they are unlocked, an AI agent that controls this browser can read them too. You can’t share files from other apps to chiro on this device anymore, but you can add them in the Inbox.</p>
      <ActionBar start={cancel}>
        <button type="button" className="primary" disabled={busy || blocked || !name.trim() || !estimate || (free != null && estimate.originalBytes > free)} onClick={() => submit(name.trim(), scope)}>
          {busy ? 'Confirm with your passkey…' : device ? 'Save selection' : 'Download to this device'}
        </button>
      </ActionBar>
    </section>
  )
}

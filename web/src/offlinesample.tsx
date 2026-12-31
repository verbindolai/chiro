import { useCallback, useEffect, useRef, useState } from 'react'
import { message } from './api.ts'
import { useFlight } from './hooks.ts'
import { channelName, lockOtherReaders } from './offlineShell.ts'
import { removeSample, unlockSample, type Sample } from './offlineTest.ts'
import { Plain } from './plain.tsx'
import { ActionBar, ErrorBox, Notice } from './ui.tsx'
import { passkeyError } from './webauthn.ts'

const minute = 60_000

/** The generated ticket that shows whether this device opens an encrypted file without a network. */
export function SampleTicket({ record }: { record: Sample }) {
  const [pdf, setPdf] = useState<Uint8Array>()
  const [error, setError] = useState('')
  const [removed, setRemoved] = useState(false)
  const [busy, run] = useFlight()
  const epoch = useRef(0)

  const lock = useCallback(() => {
    epoch.current++
    setPdf(undefined)
  }, [])

  useEffect(() => {
    if (!window.BroadcastChannel) return
    const channel = new BroadcastChannel(channelName)
    channel.onmessage = (event) => {
      if (event.data === 'lock' || event.data === 'removed') lock()
      if (event.data === 'removed') setRemoved(true)
    }
    window.addEventListener('pagehide', lock)
    return () => {
      lock()
      channel.close()
      window.removeEventListener('pagehide', lock)
    }
  }, [lock])

  useEffect(() => {
    if (!pdf) return
    let until = Date.now() + 5 * minute
    let timer: number
    function check(event?: Event) {
      clearTimeout(timer)
      if (Date.now() >= until) return lock()
      if (event && event.type !== 'visibilitychange') until = Date.now() + 5 * minute
      timer = window.setTimeout(check, until - Date.now())
    }
    const events = ['keydown', 'pointerdown', 'scroll', 'visibilitychange']
    events.forEach((name) => document.addEventListener(name, check))
    check()
    return () => {
      clearTimeout(timer)
      events.forEach((name) => document.removeEventListener(name, check))
      pdf.fill(0)
    }
  }, [pdf, lock])

  function unlock() {
    const start = epoch.current
    setError('')
    void run(async () => {
      try {
        const data = await unlockSample(record)
        if (epoch.current === start) setPdf(data)
        else data.fill(0)
      } catch (e) {
        if (epoch.current === start) setError(passkeyError(e))
      }
    })
  }

  function remove() {
    lock()
    setError('')
    void run(async () => {
      try {
        await removeSample()
        setRemoved(true)
      } catch (e) {
        setError(message(e))
      }
    })
  }

  if (removed) return <Notice kind="ok">Sample ticket removed.</Notice>
  return (
    <>
      {!pdf && <p>Close chiro, turn on airplane mode and open chiro again. If your passkey unlocks the ticket, offline access works on this device.</p>}
      {error && <ErrorBox error={error} onClose={() => setError('')} />}
      <ActionBar start={<button type="button" disabled={busy} onClick={remove}>Remove sample</button>}>
        {pdf ? <button type="button" onClick={() => { lock(); lockOtherReaders() }}>Lock</button>
          : <button type="button" disabled={busy} onClick={unlock}>Unlock sample PDF</button>}
      </ActionBar>
      {pdf && <Plain media="pdf" name="Sample ticket" title="Sample ticket" bytes={pdf} instead="Remove the sample and prepare it again online." />}
    </>
  )
}

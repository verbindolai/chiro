// How the app starts on a device with offline documents: it gives the server a few seconds, since a
// connection can hang without failing (a VPN whose other end is off, a very slow line).

import { SHARE_PATH } from './shared.ts'

/** How long the server may take to say who is signed in, where offline documents can open instead. */
const PATIENCE = 5000

/** The session from [ask], which is told to give up in time when this device has something [stored]. */
export async function startSession<T>(ask: (signal: AbortSignal) => Promise<T>, stored: Promise<boolean>, patience = PATIENCE): Promise<T> {
  const late = new AbortController()
  const timer = setTimeout(() => {
    void stored.then((here) => {
      if (here) late.abort()
    })
  }, patience)
  try {
    return await ask(late.signal)
  } finally {
    clearTimeout(timer)
  }
}

/**
 * Whether the offline documents may take the place of the page at [path]. Not where a link has to
 * reach the server, nor where shared files may be in this page's memory only.
 */
export function opensReader(path: string): boolean {
  return !['/enroll', '/connect', SHARE_PATH].includes(path)
}

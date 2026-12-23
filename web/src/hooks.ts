import { useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore, type RefObject } from 'react'
import { message } from './api.ts'
import { Flight } from './flight.ts'
import { viewGaps } from './viewgaps.ts'

/**
 * Loads [fn] when [deps] change; `reload` runs it again. Keeps the last answer while the next one
 * loads, and drops answers that come in after their deps changed.
 */
export function useLoad<T>(fn: () => Promise<T>, deps: unknown[]) {
  const key = JSON.stringify(deps)
  const [tick, setTick] = useState(0)
  const [state, setState] = useState<{ at?: string; data?: T; error?: string }>({})
  const latest = useRef(fn)
  useEffect(() => {
    latest.current = fn
  })
  const at = `${tick}:${key}`
  useEffect(() => {
    let live = true
    latest.current().then(
      (data) => {
        if (live) setState({ at, data })
      },
      (error: unknown) => {
        if (live) setState((s) => ({ at, data: s.data, error: message(error) }))
      },
    )
    return () => {
      live = false
    }
  }, [at])
  return {
    data: state.data,
    error: state.at === at ? state.error : undefined,
    loading: state.at !== at,
    reload: () => setTick((t) => t + 1),
  }
}

/**
 * Calls [reload] every [every] milliseconds while the page is on screen, and when it comes back to
 * it, for a page whose content changes on the server.
 */
export function useRefresh(reload: () => void, every: number) {
  const latest = useRef(reload)
  useEffect(() => {
    latest.current = reload
  })
  useEffect(() => {
    const again = () => {
      if (document.visibilityState === 'visible') latest.current()
    }
    const timer = window.setInterval(again, every)
    document.addEventListener('visibilitychange', again)
    return () => {
      window.clearInterval(timer)
      document.removeEventListener('visibilitychange', again)
    }
  }, [every])
}

/** Whether the media query [query] matches now, e.g. a phone's width. */
export function useMedia(query: string): boolean {
  return useSyncExternalStore(
    (changed) => {
      const list = window.matchMedia(query)
      list.addEventListener('change', changed)
      return () => list.removeEventListener('change', changed)
    },
    () => window.matchMedia(query).matches,
  )
}

/**
 * A small choice this browser remembers, such as the Vault's view. It lives in this browser only
 * and works without storage too (a private window): then it is the [initial] value each time.
 */
export function useRemembered<T extends string>(key: string, initial: T, allowed: readonly T[]): [T, (value: T) => void] {
  const [value, setValue] = useState<T>(() => {
    try {
      const stored = window.localStorage.getItem(key)
      return allowed.includes(stored as T) ? (stored as T) : initial
    } catch {
      return initial
    }
  })
  const remember = (next: T) => {
    setValue(next)
    try {
      window.localStorage.setItem(key, next)
    } catch {
      // No storage: the choice holds until the page reloads.
    }
  }
  return [value, remember]
}

/**
 * One request at a time for a form or a button (the [Flight] of a page): [busy] while it is on its
 * way, to disable the buttons that send it, and [run], which drops a second press instead of
 * sending twice.
 */
export function useFlight(): [boolean, (fn: () => Promise<void>) => Promise<boolean>] {
  const [busy, setBusy] = useState(false)
  const [flight] = useState(() => new Flight(setBusy))
  return [busy, (fn) => flight.run(fn)]
}

/**
 * Gives the element of [ref] an address for [content] held in memory (an <img>'s `src`, a link's
 * `href`), for as long as the element shows it and [shown] holds: the address is given up when
 * it goes, or when the caller says it is no longer shown (an image that did not load).
 */
export function useBlobLink(
  ref: RefObject<HTMLImageElement | HTMLAnchorElement | null>,
  content: BlobPart,
  type: string,
  shown = true,
) {
  useEffect(() => {
    const element = ref.current
    if (!element || !shown) return
    const url = URL.createObjectURL(new Blob([content], { type }))
    const attribute = element instanceof HTMLImageElement ? 'src' : 'href'
    element.setAttribute(attribute, url)
    return () => {
      element.removeAttribute(attribute)
      URL.revokeObjectURL(url)
    }
  }, [ref, content, type, shown])
}

/**
 * Keeps a dialog inside what the screen shows. A fixed box is laid out on the whole page area, which
 * a phone's keyboard covers in part and which is wider than the screen when something on the page
 * is. The gaps between the two go to the stylesheet as `--view-top`, `-right`, `-bottom` and `-left`.
 */
export function useInView(ref: RefObject<HTMLElement | null>) {
  useLayoutEffect(() => {
    const view = window.visualViewport
    const box = ref.current
    if (!view || !box) return
    const place = () => {
      const gaps = viewGaps(view, window.innerWidth, window.innerHeight)
      for (const [side, gap] of Object.entries(gaps)) box.style.setProperty(`--view-${side}`, `${gap}px`)
    }
    place()
    view.addEventListener('resize', place)
    view.addEventListener('scroll', place)
    window.addEventListener('resize', place)
    return () => {
      view.removeEventListener('resize', place)
      view.removeEventListener('scroll', place)
      window.removeEventListener('resize', place)
    }
  }, [ref])
}

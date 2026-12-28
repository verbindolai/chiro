import { useCallback, useEffect, useLayoutEffect, useRef, useState, type Dispatch, type RefObject } from 'react'
import type { ThreadAction } from './chat.ts'
import type { ChatEvent } from './types.ts'

/**
 * Reads the running turn of conversation [id] as it comes in, while it is [flying]. The browser
 * connects again by itself and names the last event it read; when it gives up, the page asks anew
 * from [seen], the last one it took in.
 */
export function useRunningTurn({
  id,
  flying,
  seen,
  dispatch,
  load,
}: {
  id: string | null
  flying: boolean
  seen: number
  dispatch: Dispatch<ThreadAction>
  load: (id: string) => void
}) {
  const last = useRef(0)
  useEffect(() => {
    last.current = seen
  })
  const [again, setAgain] = useState(0)
  useEffect(() => {
    if (!flying || id === null) return
    const source = new EventSource(`/api/chat/conversations/${id}/events?after=${last.current}`)
    let timer: number | undefined
    source.onmessage = (m: MessageEvent<string>) => {
      let event: ChatEvent
      try {
        event = JSON.parse(m.data) as ChatEvent
      } catch {
        return
      }
      dispatch({ type: 'event', event })
      if (event.type === 'done') {
        source.close()
        // The conversation is saved by now: read it, with its tokens and whether it goes on.
        load(id)
      }
    }
    source.onerror = () => {
      if (source.readyState !== EventSource.CLOSED) return
      timer = window.setTimeout(() => {
        load(id)
        setAgain((n) => n + 1)
      }, 3000)
    }
    return () => {
      source.close()
      window.clearTimeout(timer)
    }
  }, [flying, id, again, dispatch, load])
}

/** Scrolls [box], or the window without one, to its end. */
function toEnd(box: HTMLElement | null) {
  if (box) box.scrollTop = box.scrollHeight
  else window.scrollTo(0, document.documentElement.scrollHeight)
}

/**
 * Follows the answer down while you are at the end of the page, and stays where you scrolled to
 * otherwise. [scroll] is the panel's own box, empty where the window scrolls. The page goes to its
 * end again when one of the other values changes. `follow` goes back to following; `setContent` is
 * the ref of what can grow by itself.
 */
export function useFollowEnd(
  scroll: RefObject<HTMLElement | null>,
  { length, text, loaded, flying }: { length: number; text: string; loaded: boolean; flying: boolean },
) {
  const atEnd = useRef(true)
  useEffect(() => {
    // Only your own way up leaves the end: when the page grows faster than it scrolls (a card that
    // comes right after the line it replaces), it is behind for a moment and still follows.
    const own = scroll.current
    const place = () =>
      own
        ? { y: own.scrollTop, view: own.clientHeight, all: own.scrollHeight }
        : { y: window.scrollY, view: window.innerHeight, all: document.documentElement.scrollHeight }
    let last = place().y
    const onScroll = () => {
      const { y, view, all } = place()
      if (view + y >= all - 120) atEnd.current = true
      else if (y < last) atEnd.current = false
      last = y
    }
    const target = own ?? window
    target.addEventListener('scroll', onScroll, { passive: true })
    return () => target.removeEventListener('scroll', onScroll)
  }, [scroll])
  useLayoutEffect(() => {
    if (atEnd.current) toEnd(scroll.current)
  }, [scroll, length, text, loaded, flying])

  // What stands at the end can grow after it came: a request's card once chiro said what would be sent.
  const [content, setContent] = useState<HTMLElement | null>(null)
  useEffect(() => {
    if (!content || typeof ResizeObserver === 'undefined') return
    const grown = new ResizeObserver(() => {
      if (atEnd.current) toEnd(scroll.current)
    })
    grown.observe(content)
    return () => grown.disconnect()
  }, [scroll, content])

  const follow = useCallback(() => {
    atEnd.current = true
  }, [])
  return { follow, setContent }
}

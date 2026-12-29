// The chat beside the page: whether it stands there, which conversation it holds, and what was
// written and not sent yet. The choice and the conversation's id live in this tab only.
import type { AttachedView } from './types.ts'

const KEY = 'chiro.chat-panel'

/** The narrowest window with room for a page and the chat beside it. */
export const ROOM = '(min-width: 1240px)'

/** The narrowest window with room for the navigation's names too; below it the chat leaves only their icons. */
export const ROOM_FOR_NAMES = '(min-width: 1500px)'

export type Panel = {
  open: boolean
  /** The conversation it holds; null for a new one. */
  id: string | null
}

const SHUT: Panel = { open: false, id: null }

/** What [stored] says; a value that is none of ours is a panel that is shut. */
export function parsePanel(stored: string | null): Panel {
  try {
    const value = JSON.parse(stored ?? 'null') as Partial<Panel> | null
    if (value?.open !== true) return SHUT
    return { open: true, id: typeof value.id === 'string' && /^[\w-]+$/.test(value.id) ? value.id : null }
  } catch {
    return SHUT
  }
}

function stored(): string | null {
  try {
    return window.sessionStorage.getItem(KEY)
  } catch {
    return null
  }
}

let panel: Panel | null = null
const listeners = new Set<() => void>()

export function panelNow(): Panel {
  panel ??= parsePanel(stored())
  return panel
}

function set(next: Panel) {
  panel = next
  try {
    window.sessionStorage.setItem(KEY, JSON.stringify(next))
  } catch {
    // No storage: the panel stays until the page is loaded again.
  }
  listeners.forEach((listener) => listener())
}

export function watchPanel(listener: () => void): () => void {
  listeners.add(listener)
  return () => {
    listeners.delete(listener)
  }
}

/** Puts the conversation [id], or a new one, beside the page. */
export function openPanel(id: string | null) {
  set({ open: true, id })
}

/** An open panel holds the conversation [id] from now on; one that is shut stays shut. */
export function holdInPanel(id: string | null) {
  const now = panelNow()
  if (now.open && now.id !== id) set({ open: true, id })
}

/** The conversation [id] was removed, or with null every one: a panel that held it has a new one. */
export function dropFromPanel(id: string | null) {
  if (id === null || panelNow().id === id) holdInPanel(null)
}

export function closePanel() {
  set(SHUT)
}

/** Whether [path] shows the chat itself: it then has the page, and nothing stands beside it. */
export function isChatPath(path: string): boolean {
  return path === '/chat' || path.startsWith('/chat/')
}

/** Whether the chat stands beside the page now. */
export function beside(): boolean {
  return panelNow().open && !isChatPath(window.location.pathname) && window.matchMedia(ROOM).matches
}

// The page the chat was opened from: it is shown again when the chat goes beside it.
let left = '/'

export function leftFrom(address: string) {
  left = address
}

export function lastPage(): string {
  return left
}

/** What stands in a conversation's field, kept while the chat moves between its page and the panel. */
export type Draft = { text: string; attached: AttachedView[] }

const EMPTY: Draft = { text: '', attached: [] }
const drafts = new Map<string, Draft>()

export function draftOf(id: string | null): Draft {
  return drafts.get(id ?? '') ?? EMPTY
}

export function keepDraft(id: string | null, draft: Draft) {
  if (draft.text || draft.attached.length > 0) drafts.set(id ?? '', draft)
  else drafts.delete(id ?? '')
}

/** Whether a conversation's field holds something that was not sent. */
export const hasChatDrafts = () => drafts.size > 0

/** Whoever signs in next in this tab finds neither the panel nor a draft. */
export function forgetChat() {
  drafts.clear()
  left = '/'
  closePanel()
}

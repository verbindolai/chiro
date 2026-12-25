// What the Approvals page and the chat share about requests that wait for you, apart from their
// components: which are decided together, and what a request that comes while you look at the page does.
import { count } from './format.ts'
import type { ApprovalView } from './types.ts'

/** Whether [r] may be decided together with others: values in clear and documents in quarantine are asked for alone. */
export function joins(r: ApprovalView): boolean {
  return r.kind !== 'reveal' && !r.flagged
}

/** Whether [r] waits for your answer: not while an hour you gave its client lets it pass. */
export function waits(r: ApprovalView): boolean {
  return r.status === 'pending' && !r.covered
}

/** The cards on the Approvals page, and what you did on them. */
export type Desk = {
  /** The cards in the order they came. A new one goes below: none moves away under your finger. */
  cards: string[]
  /** Every request the page has shown or was told of. */
  known: ReadonlySet<string>
  /** Requests that are not ticked. */
  left: ReadonlySet<string>
  /** Requests that came to a card you were already looking at, until you tick them. */
  fresh: ReadonlySet<string>
  /** The cards with ticks: one keeps them until its last request is decided. */
  ticks: ReadonlySet<string>
}

export const EMPTY_DESK: Desk = { cards: [], known: new Set(), left: new Set(), fresh: new Set(), ticks: new Set() }

/** The card [r] stands on: its client's, or one of its own. */
function cardOf(r: ApprovalView): string {
  return joins(r) ? `client ${r.client}` : `request ${r.id}`
}

/** The requests in [all] that wait, oldest first: ids sort by time. */
function waiting(all: ApprovalView[]): ApprovalView[] {
  return all.filter(waits).sort((a, b) => (a.id < b.id ? -1 : 1))
}

/**
 * [desk] once the server listed [all]. A client's first requests come ticked. One that comes to a card
 * already on the page does not: a click on Approve never takes a document along that you had not seen.
 */
export function arrive(desk: Desk, all: ApprovalView[]): Desk {
  const open = waiting(all)
  const keys = new Set(open.map(cardOf))
  const cards = [...desk.cards.filter((key) => keys.has(key)), ...[...keys].filter((key) => !desk.cards.includes(key))]
  const came = open.filter((r) => joins(r) && !desk.known.has(r.id) && desk.cards.includes(cardOf(r))).map((r) => r.id)
  const fresh = new Set([...desk.fresh, ...came])
  const ticks = cards.filter((key) => {
    const on = open.filter((r) => joins(r) && cardOf(r) === key)
    return on.length > 1 || (on.length > 0 && desk.ticks.has(key)) || on.some((r) => fresh.has(r.id))
  })
  return {
    cards,
    known: new Set([...desk.known, ...all.map((r) => r.id)]),
    left: new Set([...desk.left, ...came]),
    fresh,
    ticks: new Set(ticks),
  }
}

/** [desk] after you changed the ticks to all but [left]: what you ticked is not new to you any more. */
export function tick(desk: Desk, left: ReadonlySet<string>): Desk {
  return { ...desk, left, fresh: new Set([...desk.fresh].filter((id) => left.has(id))) }
}

/** The cards of [desk] with their requests from [all], oldest first; with [ticks], decided together. */
export function cards(desk: Desk, all: ApprovalView[]): { key: string; requests: ApprovalView[]; ticks: boolean }[] {
  const open = waiting(all)
  return desk.cards
    .map((key) => ({ key, requests: open.filter((r) => cardOf(r) === key), ticks: desk.ticks.has(key) }))
    .filter((card) => card.requests.length > 0)
}

/**
 * The request of [asked] an hour is given with. An hour given with a document undoes your denial of that
 * very document, so it is one you have not denied its client in [all], as long as there is one.
 */
export function hourWith(asked: ApprovalView[], all: ApprovalView[]): ApprovalView {
  const denied = (r: ApprovalView) => all.some((d) => d.status === 'denied' && joins(d) && d.client === r.client && d.doc === r.doc)
  return asked.find((r) => !denied(r)) ?? asked[0]
}

/** An answer for the ticked documents; the chat can also go on without them. */
export type Answer = 'once' | 'deny' | 'skip'

/** What became of an answer for several documents: how many got it, how many did not and why. */
export type Answered = { action: Answer; done: number; failed: number; why: string }

/** What to say of the documents an answer did not reach; null when it reached all. */
export function notAnswered({ failed, why }: Answered): string | null {
  return failed === 0 ? null : `${count(failed, 'document')} could not be answered for: ${why}`
}

import { count } from './format.ts'
import type { Overview } from './types.ts'

/** The browser tab's title: the vault's name first, so that two instances can be told apart. */
export function tabTitle(vault?: string | null): string {
  return vault ? `${vault} · chiro` : 'chiro'
}

/** The Overview's title: a greeting for the time of day here, for an owner who gave their name. */
export function greeting(owner: string | null | undefined, hour = new Date().getHours()): string {
  if (!owner) return 'Overview'
  const time = hour >= 5 && hour < 12 ? 'morning' : hour >= 12 && hour < 18 ? 'afternoon' : 'evening'
  return `Good ${time}, ${owner}`
}

type Waiting = Pick<Overview, 'inbox' | 'pendingApprovals' | 'pendingPlans' | 'doctor' | 'quarantined'>

/** How many things under "Needs you" wait. */
export function waiting(data: Waiting): number {
  return data.inbox + data.pendingApprovals + data.pendingPlans + (data.doctor?.open ?? 0) + (data.quarantined ?? 0)
}

/** The sentence under the greeting; none while nothing waits, which the page says itself. */
export function waitingLine(data: Waiting): string | undefined {
  const n = waiting(data)
  return n > 0 ? `${count(n, 'thing')} ${n === 1 ? 'needs' : 'need'} you.` : undefined
}

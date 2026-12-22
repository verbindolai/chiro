import type { ServerView } from './types.ts'

/** The token chiro sends pushes with, to an ntfy server with accounts. */
export const NTFY_TOKEN = 'CHIRO_NTFY_TOKEN'

/** Whether [name] is set under Pushes: the ntfy companion's token stays in .env, which it shares with ntfy. */
export function isPushToken(name: string, server: ServerView): boolean {
  return name === NTFY_TOKEN && !('ntfy' in server.companions)
}

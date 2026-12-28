import { api, message } from './api.ts'
import type { Done } from './types.ts'

/** Sends a change; null when it went through, after telling [done] what the server said, else what went wrong. */
export async function change(path: string, body: unknown, done: (message: string) => void): Promise<string | null> {
  try {
    const answer = await api.post<Done>(path, body)
    done(answer.message ?? 'Done.')
    return null
  } catch (e) {
    return message(e)
  }
}

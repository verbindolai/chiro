import assert from 'node:assert/strict'
import { test } from 'node:test'
import { mergeSuggested, suggestedValues } from '../src/suggested.ts'
import type { InboxDoc } from '../src/types.ts'

const item = (suggestion: InboxDoc['suggestion']) =>
  ({ doc: { title: 'scan-0815' }, suggestion }) as unknown as InboxDoc
const today = '2026-02-03'

test('a form nobody touched takes the new suggestion', () => {
  const before = suggestedValues(item(null), today)
  const after = suggestedValues(item({ folder: '10-19 A/11 B/11.01 C', title: 'Rechnung', date: '2026-01-02', tags: ['x'] } as InboxDoc['suggestion']), today)
  assert.equal(before.title, 'scan-0815')
  assert.equal(before.date, today)
  assert.deepEqual(mergeSuggested(before, before, after), after)
})

test('what the owner changed stays, the other fields follow', () => {
  const before = suggestedValues(item(null), today)
  const after = { ...before, folder: '10-19 A/11 B/11.01 C', title: 'Rechnung', tags: ['x'] }
  const typed = { ...before, title: 'Mein Titel', tags: ['y'] }
  assert.deepEqual(mergeSuggested(typed, before, after), { ...after, title: 'Mein Titel', tags: ['y'] })
})

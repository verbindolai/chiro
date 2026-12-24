import assert from 'node:assert/strict'
import { test } from 'node:test'
import { changeDraft, draftValues, forgetDrafts, hasDrafts, keepDrafts, mergeSuggested, suggestedValues } from '../src/suggested.ts'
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

test('a draft keeps the owner\'s folder, and the other fields follow a newer suggestion', () => {
  const first = suggestedValues(item({ folder: '10-19 A/11 B/11.01 C', title: 'Rechnung', tags: [] } as unknown as InboxDoc['suggestion']), today)
  const draft = changeDraft(undefined, first, { folder: '10-19 A/12 D/12.03 E' })
  assert.equal(draftValues(draft, first).folder, '10-19 A/12 D/12.03 E')
  const later = { ...first, folder: '10-19 A/11 B/11.02 F', title: 'Rechnung Januar' }
  assert.deepEqual(draftValues(draft, later), { ...later, folder: '10-19 A/12 D/12.03 E' })
  // Changed again after the newer suggestion: the folder is still the owner's.
  const again = changeDraft(draft, later, { type: 'invoice' })
  assert.deepEqual(draftValues(again, later), { ...later, folder: '10-19 A/12 D/12.03 E', type: 'invoice' })
})

test('a draft back at the suggestion is none', () => {
  const s = suggestedValues(item(null), today)
  const draft = changeDraft(undefined, s, { title: 'Mein Titel' })
  assert.equal(changeDraft(draft, s, { title: s.title }), undefined)
  // The tier of a new folder alone is a change too.
  assert.equal(changeDraft(undefined, s, { tier: 'sealed' })?.tier, 'sealed')
})

test('changes are waiting until the last draft is gone', () => {
  const s = suggestedValues(item(null), today)
  assert.equal(hasDrafts(), false)
  keepDrafts({ d1: changeDraft(undefined, s, { title: 'Mein Titel' })! })
  assert.equal(hasDrafts(), true)
  keepDrafts({})
  assert.equal(hasDrafts(), false)
  keepDrafts({ d1: changeDraft(undefined, s, { title: 'Mein Titel' })! })
  forgetDrafts()
  assert.equal(hasDrafts(), false)
})

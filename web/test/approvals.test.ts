import assert from 'node:assert/strict'
import { test } from 'node:test'
import { arrive, cards, EMPTY_DESK, hourWith, joins, notAnswered, tick, type Desk } from '../src/approvals.ts'
import type { ApprovalView } from '../src/types.ts'

const request = (id: string, more: Partial<ApprovalView> = {}): ApprovalView => ({
  id,
  client: 'A',
  clientName: 'Agent A',
  doc: `doc-${id}`,
  tier: 'ask',
  reasons: ['tier ask'],
  redacted: false,
  created: '',
  expires: '',
  status: 'pending',
  flagged: false,
  kind: 'read',
  ...more,
})

/** The cards as the page shows them: each request by its id, `-` before one that is not ticked. */
const shown = (desk: Desk, all: ApprovalView[]) =>
  cards(desk, all).map((c) => (c.ticks ? c.requests.map((r) => (desk.left.has(r.id) ? `-${r.id}` : r.id)) : c.requests[0].id))

test('requests of one client stand together; quarantine, values in clear and a single one stand alone', () => {
  const all = [
    request('6', { kind: 'reveal' }),
    request('5'),
    request('4', { flagged: true }),
    request('3', { client: 'B' }),
    request('2'),
    request('1', { status: 'denied' }),
  ]
  assert.deepEqual(all.filter(joins).map((r) => r.id), ['5', '3', '2', '1'])
  // Oldest first, all ticked.
  assert.deepEqual(shown(arrive(EMPTY_DESK, all), all), [['2', '5'], '3', '4', '6'])
})

test('a request that comes to a card on the page is not ticked, and leaves your ticks as they are', () => {
  let all = [request('1'), request('2')]
  let desk = arrive(EMPTY_DESK, all)
  desk = tick(desk, new Set(['1']))
  all = [...all, request('3'), request('4', { client: 'B' }), request('5', { client: 'B' })]
  desk = arrive(desk, all)
  // Another client's first requests come ticked, on a card below.
  assert.deepEqual(shown(desk, all), [['-1', '2', '-3'], ['4', '5']])
  assert.deepEqual([...desk.fresh], ['3'])
  // The same list again changes nothing, and what you tick is not new any more.
  desk = tick(arrive(desk, all), new Set(['1']))
  assert.deepEqual(shown(desk, all), [['-1', '2', '3'], ['4', '5']])
  assert.deepEqual([...desk.fresh], [])
})

test('what takes the place of a single request is not approved by a click meant for that one', () => {
  let all = [request('1')]
  let desk = arrive(EMPTY_DESK, all)
  assert.deepEqual(shown(desk, all), ['1'])
  // Decided elsewhere, while its client asked for another document.
  all = [request('1', { status: 'approved' }), request('2')]
  desk = arrive(desk, all)
  assert.deepEqual(shown(desk, all), [['-2']])
})

test('a card keeps its ticks for its last document, and its place', () => {
  let all = [request('1'), request('2'), request('3', { client: 'B' })]
  let desk = tick(arrive(EMPTY_DESK, all), new Set(['2']))
  all = [request('1', { status: 'approved' }), request('2'), request('3', { client: 'B' })]
  desk = arrive(desk, all)
  assert.deepEqual(shown(desk, all), [['-2'], '3'])
  // Once nothing of the client waits, its card is gone; its next request comes as a first one.
  all = [request('3', { client: 'B' })]
  desk = arrive(desk, all)
  all = [...all, request('4')]
  assert.deepEqual(shown(arrive(desk, all), all), ['3', '4'])
})

test('what an hour covers is on no card, and comes back as you left it when the hour ends', () => {
  let all = [request('1'), request('2'), request('3')]
  let desk = tick(arrive(EMPTY_DESK, all), new Set(['3']))
  all = [request('1', { status: 'approved', scope: 'hour' }), request('2', { covered: true }), request('3', { covered: true })]
  desk = arrive(desk, all)
  assert.deepEqual(shown(desk, all), [])
  all = [all[0], request('2'), request('3')]
  desk = arrive(desk, all)
  assert.deepEqual(shown(desk, all), [['2', '-3']])
})

test('an hour is given with a document you have not denied', () => {
  const all = [request('0', { doc: 'x', status: 'denied' }), request('1', { doc: 'x', pages: '2' }), request('2')]
  assert.equal(hourWith(all.slice(1), all).id, '2')
  assert.equal(hourWith([all[1]], all).id, '1')
  // Another client's denial does not count.
  assert.equal(hourWith(all.slice(1), [request('0', { doc: 'x', status: 'denied', client: 'B' })]).id, '1')
})

test('an answer that did not reach every document says how many, and why', () => {
  assert.equal(notAnswered({ action: 'once', done: 2, failed: 0, why: '' }), null)
  assert.equal(
    notAnswered({ action: 'once', done: 1, failed: 2, why: 'request 1 is denied already' }),
    '2 documents could not be answered for: request 1 is denied already',
  )
})

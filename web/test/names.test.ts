// The vault's name and the owner's (src/names.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { greeting, tabTitle, waiting, waitingLine } from '../src/names.ts'

const none = { inbox: 0, pendingApprovals: 0, pendingPlans: 0 }

test('the tab starts with the vault’s name', () => {
  assert.equal(tabTitle('Test vault'), 'Test vault · chiro')
  assert.equal(tabTitle(null), 'chiro')
  assert.equal(tabTitle(undefined), 'chiro')
})

test('the greeting follows the time of day, and needs a name', () => {
  assert.equal(greeting('Alex', 4), 'Good evening, Alex')
  assert.equal(greeting('Alex', 5), 'Good morning, Alex')
  assert.equal(greeting('Alex', 11), 'Good morning, Alex')
  assert.equal(greeting('Alex', 12), 'Good afternoon, Alex')
  assert.equal(greeting('Alex', 18), 'Good evening, Alex')
  assert.equal(greeting(null, 9), 'Overview')
})

test('everything under "Needs you" counts, and nothing says nothing', () => {
  assert.equal(waiting(none), 0)
  assert.equal(waitingLine(none), undefined)
  assert.equal(waitingLine({ ...none, inbox: 1 }), '1 thing needs you.')
  const doctor = { problems: 9, open: 2, notices: 0, finished: '2026-01-02T03:04:05Z' }
  assert.equal(waitingLine({ inbox: 3, pendingApprovals: 1, pendingPlans: 1, quarantined: 1, doctor }), '8 things need you.')
})

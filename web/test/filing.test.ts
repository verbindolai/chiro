import assert from 'node:assert/strict'
import { test } from 'node:test'
import { complete, emptyRule, inWords, missed, monthName, movedRule, ofAll, ruleFrom, withRule } from '../src/filing.ts'
import type { FilingRule } from '../src/types.ts'

const rule = (name: string, id?: string): FilingRule => ({ ...emptyRule(), name, id })
const names = (rules: FilingRule[]) => rules.map((r) => r.name)

test('a rule made from a letter looks for its sender', () => {
  const made = ruleFrom({ folder: '10-19 A/11 B/11.01 C', correspondent: ' Musterwerk ' })
  assert.equal(made.name, 'Musterwerk letters')
  assert.deepEqual(made.conditions, [{ where: 'head', any: ['Musterwerk'] }])
  assert.ok(complete(made))
  assert.ok(!complete(ruleFrom({ folder: '10-19 A/11 B/11.01 C', correspondent: '' })))
  assert.ok(!complete({ ...emptyRule(), conditions: [{ where: 'text', any: ['x'] }] }))
})

test('a new rule goes last, or before the one that decided; an edited one keeps its place', () => {
  const rules = [rule('a', '1'), rule('b', '2')]
  assert.deepEqual(names(withRule(rules, rule('c'))), ['a', 'b', 'c'])
  assert.deepEqual(names(withRule(rules, rule('c'), 'b')), ['a', 'c', 'b'])
  assert.deepEqual(names(withRule(rules, rule('c'), 'gone')), ['a', 'b', 'c'])
  assert.deepEqual(names(withRule(rules, rule('new', '1'))), ['new', 'b'])
  assert.deepEqual(names(movedRule(rules, 1, -1)), ['b', 'a'])
})

test('conditions read as a sentence', () => {
  const said = inWords(
    {
      ...emptyRule(),
      conditions: [
        { where: 'head', any: ['Allbund', 'Musterwerk'] },
        { where: 'added_by', any: ['you', 'client:1'] },
      ],
      exceptions: [{ where: 'text', any: ['Mahnung'] }],
    },
    [{ value: 'you', name: 'you' }],
  )
  assert.equal(said, 'File name or letterhead has “Allbund” or “Musterwerk”, and added by you or client:1, but not if text has “Mahnung”')
})

test('results are counts, and a source without a suggestion has a dash', () => {
  assert.equal(ofAll({ right: 11, of: 12 }), '11 of 12')
  assert.equal(ofAll({ right: 0, of: 3 }), '0 of 3')
  assert.equal(ofAll({ right: 0, of: 0 }), '–')
  assert.equal(monthName('2026-01', 'en-GB'), 'Jan 2026')
  assert.equal(missed({ changed: 7, none: 1 }), 'You changed the folder of 7. 1 had no suggestion.')
  assert.equal(missed({ changed: 0, none: 0 }), '')
})

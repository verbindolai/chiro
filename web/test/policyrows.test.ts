import assert from 'node:assert/strict'
import { test } from 'node:test'
import { emptyRule, ruleApplies, settingLines, tierExtras } from '../src/policyForm.ts'

test('a rule says which documents it applies to', () => {
  assert.equal(ruleApplies(emptyRule()), 'Applies to no document yet')
  assert.equal(ruleApplies({ ...emptyRule(), tags: 'steuer/*' }), 'Tag steuer/*')
  assert.equal(ruleApplies({ ...emptyRule(), types: 'payslip, invoice', correspondents: '"Nord, Süd"' }), 'Type payslip or invoice, and correspondent Nord, Süd')
})

test('a tier says what holds beside what clients get', () => {
  const tier = { id: 'ask', name: 'Ask', local: 'approve', cloud: 'approve_redacted', reveal: true, encryption: true, offline: true }
  assert.equal(tierExtras(tier, true, false), 'Single values on request, encrypted, offline access')
  assert.equal(tierExtras(tier, false, true), 'Single values on request, encrypted once encryption is on')
  assert.equal(tierExtras({ ...tier, reveal: false, encryption: false }, false, false), '')
})

test('settings read as one line each', () => {
  const lines = settingLines(
    { defaultTier: 'ask', trashRetentionDays: 30, askSearch: 'none', askSearchMetadata: 'title', bulkBrakeDocuments: 1, bulkBrakeKilobytes: 500, bulkBrakeReveals: 5, searchModel: 'idle' },
    [],
  )
  assert.equal(lines.defaults, 'ask where no folder sets a tier. Trash is deleted after 30 days.')
  assert.equal(lines.waiting, 'A client’s search doesn’t find them. It sees their id, type, date, folder and title.')
  assert.equal(lines.limits, '1 document, 500 KB of text, 5 requests for single values.')
})

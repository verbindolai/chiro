import assert from 'node:assert/strict'
import { test } from 'node:test'
import { asks, covered, nameOf, verdict, wordsFor } from '../src/doctorwords.ts'
import type { DoctorFinding, DoctorKind } from '../src/types.ts'

const kind = (code: string, findings: Partial<DoctorFinding>[], notice = false): DoctorKind => ({
  code,
  label: code,
  notice,
  meaning: '',
  action: '',
  findings: findings.map((f) => ({ path: '10-19 A/11 B/11.01 C/Brief.pdf', message: 'x', ...f })),
})

test('the verdict counts only what may be lost', () => {
  assert.deepEqual(verdict([]), { ok: true, title: 'Nothing is damaged' })
  assert.equal(verdict([kind('duplicate_content', [{}]), kind('number_gap', [{}], true)]).ok, true)
  assert.equal(verdict([kind('hash_mismatch', [{}])]).title, '1 document may be damaged')
  assert.equal(verdict([kind('hash_mismatch', [{}]), kind('bad_frontmatter', [{}])]).title, '2 things to fix')
})

test('the check says where its documents are, unless all are filed or a report does not know', () => {
  assert.deepEqual(covered({ documents: 742, filed: 627, inbox: 0, trash: 115 }), {
    total: '742 documents checked',
    where: '627 filed and 115 in the trash',
  })
  assert.equal(covered({ documents: 6, filed: 3, inbox: 1, trash: 2 }).where, '3 filed, 1 in the inbox and 2 in the trash')
  assert.equal(covered({ documents: 3, filed: 3, inbox: 0, trash: 0 }).where, null)
  assert.equal(covered({ documents: 742 }).where, null)
})

test('a duplicate names its folders, a tier the one that counts', () => {
  const twice = kind('duplicate_content', [
    { title: 'Rechnung', copies: ['11.01 C', '12.02 D'].map((f) => ({ id: f, path: `10-19 A/11 B/${f}/x.pdf`, title: 'Rechnung' })) },
  ])
  assert.equal(wordsFor(twice).one(twice.findings[0]), 'The same document is filed twice')
  assert.equal(wordsFor(twice).line(twice.findings[0]), 'Rechnung, in 11.01 C and 12.02 D')
  const tier = kind('tier_loosening', [{ title: 'Befund', tier: 'open', above: 'sealed' }])
  assert.equal(wordsFor(tier).line(tier.findings[0]), 'Befund is set to Open, but its folder is Sealed. It stays Sealed.')
})

test('trashed notes ask nothing, unmarked PDFs do, and an unknown kind speaks for itself', () => {
  assert.equal(asks(kind('schema_violation', [{}], true)), false)
  assert.equal(asks(kind('flags_missing', [{}], true)), true)
  assert.equal(wordsFor(kind('something_new', [{}])).group, 'decide')
  assert.equal(nameOf({ path: 'a/Brief.pdf.md', message: '' }), 'Brief.pdf')
})

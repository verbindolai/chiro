// What a plan does, in words (src/planwords.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { appliedDetail, consequence, groups, groupTitle, past, planTitle, shortFolder } from '../src/planwords.ts'

const op = (op: string, target: string | null = null) => ({ op, target })

test('the same change to several documents is said once', () => {
  const all = groups([op('decrypt', 'a'), op('decrypt', 'b'), op('decrypt', 'c')])
  assert.equal(all.length, 1)
  assert.equal(planTitle(all), 'Decrypt 3 documents')
  assert.equal(consequence('decrypt', 3), 'They are stored unencrypted on the server again.')
})

test('the changes to one document stand together, wherever they are in the plan', () => {
  const all = groups([op('move', 'a'), op('trash', 'b'), op('rename', 'a')])
  assert.deepEqual(
    all.map((g) => [groupTitle(g), g.items.map((i) => i.ops.map((o) => o.op))]),
    [
      ['Change a document', [['move', 'rename']]],
      ['Move a document to the trash', [['trash']]],
    ],
  )
  assert.equal(planTitle(all), 'Change 2 documents')
})

test('a new filing suggestion beside OCR leaves the heading alone', () => {
  assert.equal(planTitle(groups([op('ocr', 'a'), op('suggest', 'a')])), 'Make a scan searchable')
  assert.equal(planTitle(groups([op('suggest', 'a')])), 'Update a filing suggestion')
})

test('folders have no document: each is an item of its own', () => {
  const all = groups([op('renumber_folder'), op('renumber_folder')])
  assert.equal(planTitle(all), 'Renumber 2 folders')
  assert.equal(planTitle(groups([op('create_folder'), op('move', 'a')])), 'Make 2 changes')
})

test('every kind the server names has its words, in the past too', () => {
  const api = readFileSync(new URL('../../server/src/main/kotlin/chiro/server/web/PlansApi.kt', import.meta.url), 'utf8')
  const body = /private fun name\(op: Op\): String =([\s\S]*?)\n {4}}\n/.exec(api)![1]
  const kinds = [...body.matchAll(/"([a-z_]+)"/g)].map((m) => m[1]).filter((k) => k !== 'op')
  assert.ok(kinds.length >= 24, `${kinds.length} kinds`)
  for (const kind of kinds) {
    const title = groupTitle(groups([op(kind, 'a')])[0])
    assert.notEqual(title, 'Change a document', kind)
    assert.notEqual(past(title), title, kind)
  }
})

test('a kind the app does not know yet still reads as a change', () => {
  assert.equal(planTitle(groups([op('teleport', 'a')])), 'Change a document')
})

test('a folder is named from its ID on', () => {
  assert.equal(shortFolder('50-59 Zuhause/52 Energie/52.01 Strom'), '52.01 Strom')
  assert.equal(shortFolder('50-59 Zuhause/52 Energie/52.01 Strom/2026'), '52.01 Strom/2026')
  assert.equal(shortFolder('50-59 Zuhause/52 Energie'), '52 Energie')
  assert.equal(shortFolder('.trash'), 'Trash')
})

test('an applied change says where to and what', () => {
  const move = { op: 'move', to: '50-59 Zuhause/52 Energie/52.01 Strom' }
  const meta = { op: 'set_metadata', keys: ['title', 'date_source'] }
  assert.equal(appliedDetail([move], 'move'), 'to 52.01 Strom')
  assert.equal(appliedDetail([move, meta], null), 'moved to 52.01 Strom · changed title, date source')
})

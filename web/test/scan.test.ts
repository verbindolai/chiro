// Photographed pages: the geometry and the PDF around them (src/scan.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { pdfOf, perspective, scanFile, scanName, straighten, straightSize, turnCorners, usable, type Corners } from '../src/scan.ts'

const paper: Corners = [
  { x: 0.2, y: 0.1 },
  { x: 0.9, y: 0.2 },
  { x: 0.8, y: 0.95 },
  { x: 0.1, y: 0.8 },
]
const near = (a: number, b: number) => assert.ok(Math.abs(a - b) < 1e-9, `${a} is not ${b}`)

test('the straight page has its corners where the paper has them', () => {
  const at = perspective(paper)
  for (const [i, [u, v]] of ([[0, 0], [1, 0], [1, 1], [0, 1]] as const).entries()) {
    near(at(u, v).x, paper[i]!.x)
    near(at(u, v).y, paper[i]!.y)
  }
})

test('corners turned with the photo stay on the paper, first the top left', () => {
  const turned = turnCorners(paper, 1)
  // A quarter to the right: the bottom left comes to the top left.
  near(turned[0].x, 1 - paper[3].y)
  near(turned[0].y, paper[3].x)
  assert.ok([1, 2, 3].every((n) => usable(turnCorners(paper, n))))
  for (const n of [0, 1, 2, 3]) {
    turnCorners(turnCorners(paper, n), -n).forEach((p, i) => {
      near(p.x, paper[i]!.x)
      near(p.y, paper[i]!.y)
    })
  }
})

test('corners that cross or make a dent are refused', () => {
  const [a, b, c, d] = paper
  assert.equal(usable(paper), true)
  assert.equal(usable([b, a, c, d]), false)
  assert.equal(usable([a, b, { x: 0.3, y: 0.3 }, d]), false)
})

test('a page keeps its proportions and is cut at the longest side', () => {
  const px = (w: number, h: number): Corners => [{ x: 0, y: 0 }, { x: w, y: 0 }, { x: w, y: h }, { x: 0, y: h }]
  assert.deepEqual(straightSize(px(300, 400), 1000), { width: 300, height: 400 })
  assert.deepEqual(straightSize(px(3000, 4000), 1000), { width: 750, height: 1000 })
})

test('what lies inside the corners fills the page', () => {
  // Black, with a white field from (2, 2) to (6, 8).
  const photo = { data: new Uint8ClampedArray(10 * 10 * 4), width: 10, height: 10 }
  for (let y = 2; y < 8; y++) for (let x = 2; x < 6; x++) photo.data.fill(255, (y * 10 + x) * 4, (y * 10 + x) * 4 + 4)
  const page = { data: new Uint8ClampedArray(4 * 6 * 4), width: 4, height: 6 }
  straighten(photo, [{ x: 2, y: 2 }, { x: 6, y: 2 }, { x: 6, y: 8 }, { x: 2, y: 8 }], page)
  assert.ok(page.data.every((v) => v === 255))
})

test('the PDF has a page per picture, and its table finds every object', async () => {
  const jpeg = new Uint8Array([0xff, 0xd8, 0xff, 0xd9])
  const bytes = Buffer.from(await pdfOf([{ jpeg, width: 2480, height: 3508 }, { jpeg, width: 400, height: 200 }]).arrayBuffer())
  const pdf = bytes.toString('latin1')
  assert.ok(pdf.startsWith('%PDF-1.4\n'))
  assert.match(pdf, /\/Count 2 /)
  assert.match(pdf, /\/MediaBox \[0 0 595\.26 842\.00\]/)
  assert.match(pdf, /\/MediaBox \[0 0 842\.00 421\.00\]/)
  const table = Number(/startxref\n(\d+)/.exec(pdf)![1])
  assert.ok(pdf.startsWith('xref\n0 9\n', table))
  const offsets = [...pdf.slice(table).matchAll(/(\d{10}) 00000 n /g)].map((m) => Number(m[1]))
  assert.equal(offsets.length, 8)
  offsets.forEach((offset, i) => assert.ok(pdf.startsWith(`${i + 1} 0 obj\n`, offset)))
})

test('one photo left as it is goes in as it is', async () => {
  const photo = new File(['x'], 'IMG_1.jpg', { type: 'image/jpeg' })
  const file = await scanFile([{ id: 1, photo, turns: 0, corners: null }])
  assert.equal(file.name, 'IMG_1.jpg')
  assert.equal(file.content, photo)
})

test('a scan is named by its time', () => {
  assert.equal(scanName(new Date(2026, 0, 5, 9, 7, 3)), 'Scan 2026-01-05 090703')
})

import assert from 'node:assert/strict'
import { test } from 'node:test'
import { viewGaps } from '../src/viewgaps.ts'

const none = { top: 0, right: 0, bottom: 0, left: 0 }
const phone = { offsetLeft: 0, offsetTop: 0, width: 375, height: 812, scale: 1 }

test('a dialog has the whole screen when all of the page area shows', () => {
  assert.deepEqual(viewGaps(phone, 375, 812), none)
})

test('the keyboard takes its height from the bottom, also once the browser moved the view down', () => {
  assert.deepEqual(viewGaps({ ...phone, height: 470 }, 375, 812), { ...none, bottom: 342 })
  assert.deepEqual(viewGaps({ ...phone, height: 470, offsetTop: 100 }, 375, 812), { ...none, top: 100, bottom: 242 })
})

test('a page wider than the screen does not take the dialog along', () => {
  assert.deepEqual(viewGaps(phone, 573, 812), { ...none, right: 198 })
  assert.deepEqual(viewGaps({ ...phone, offsetLeft: 98 }, 573, 812), { ...none, left: 98, right: 100 })
})

test('zooming in leaves the dialog as it is, and so does a scrollbar', () => {
  assert.deepEqual(viewGaps({ offsetLeft: 60, offsetTop: 90, width: 187, height: 406, scale: 2 }, 375, 812), none)
  assert.deepEqual(viewGaps({ ...phone, width: 1265, height: 800 }, 1280, 800), none)
})

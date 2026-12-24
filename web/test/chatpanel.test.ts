import assert from 'node:assert/strict'
import { test } from 'node:test'
import { closePanel, draftOf, dropFromPanel, forgetChat, hasChatDrafts, holdInPanel, isChatPath, keepDraft, openPanel, panelNow, parsePanel } from '../src/chatpanel.ts'

test('what is stored opens the panel only when it is ours', () => {
  assert.deepEqual(parsePanel(null), { open: false, id: null })
  assert.deepEqual(parsePanel('{'), { open: false, id: null })
  assert.deepEqual(parsePanel('{"open":false,"id":"a1"}'), { open: false, id: null })
  assert.deepEqual(parsePanel('{"open":true,"id":"a1"}'), { open: true, id: 'a1' })
  assert.deepEqual(parsePanel('{"open":true,"id":"../x"}'), { open: true, id: null })
})

test('an open panel follows the conversation, a shut one stays shut', () => {
  holdInPanel('a1')
  assert.equal(panelNow().open, false)
  openPanel(null)
  holdInPanel('a1')
  assert.deepEqual(panelNow(), { open: true, id: 'a1' })
  closePanel()
  assert.equal(panelNow().open, false)
})

test('a draft is kept per conversation, and none is left after signing out', () => {
  keepDraft(null, { text: 'new', attached: [] })
  keepDraft('a1', { text: 'old', attached: [] })
  assert.equal(draftOf(null).text, 'new')
  assert.equal(draftOf('a1').text, 'old')
  keepDraft('a1', { text: '', attached: [] })
  assert.equal(draftOf('a1').text, '')
  assert.equal(hasChatDrafts(), true)
  forgetChat()
  assert.equal(draftOf(null).text, '')
  assert.equal(hasChatDrafts(), false)
})

test('the chat has the page at its own addresses only', () => {
  assert.equal(isChatPath('/chat'), true)
  assert.equal(isChatPath('/chat/a1'), true)
  assert.equal(isChatPath('/chats'), false)
})

test('a panel lets go of a conversation that was removed', () => {
  openPanel('a1')
  dropFromPanel('b2')
  assert.equal(panelNow().id, 'a1')
  dropFromPanel('a1')
  assert.deepEqual(panelNow(), { open: true, id: null })
  closePanel()
})

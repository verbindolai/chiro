import { open, readHeader } from './open.js'

// Shown in the browser; anything else, HTML and SVG above all, could run scripts and is only saved.
const VIEWABLE = ['application/pdf', 'image/png', 'image/jpeg', 'image/webp', 'image/gif']

const $ = (id) => document.getElementById(id)

function show(id) {
  for (const part of document.querySelectorAll('main > section')) part.hidden = part.id !== id
}

function fail(title, hint) {
  $('fail-title').textContent = title
  $('fail-hint').textContent = hint
  show('fail')
}

const size = (n) => (n < 1e6 ? `${Math.max(1, Math.round(n / 1e3))} KB` : `${(n / 1e6).toFixed(1)} MB`)

const INCOMPLETE = ['This link is incomplete', 'Part of it got lost. Copy the whole link, or ask for a new one.']

async function start() {
  const secret = location.hash.slice(1)
  if (!secret) return fail(...INCOMPLETE)
  const response = await fetch(`${location.pathname}/file`)
  if (response.status === 404) return fail('This link is no longer available', 'Ask the person who sent it for a new one.')
  if (!response.ok) throw new Error(`status ${response.status}`)
  const file = await response.arrayBuffer()
  const { expires, needsPassword } = readHeader(file)
  const until = expires.toLocaleString(undefined, { weekday: 'long', hour: '2-digit', minute: '2-digit' })
  $('until').textContent = `Available until ${until}`

  if (!needsPassword) {
    try {
      return present(await open(file, secret))
    } catch {
      return fail(...INCOMPLETE)
    }
  }
  show('locked')
  $('password').focus()
  $('locked').addEventListener('submit', async (event) => {
    event.preventDefault()
    $('unlock').disabled = true
    $('wrong').textContent = ''
    try {
      present(await open(file, secret, $('password').value))
    } catch {
      $('wrong').textContent = 'That password does not open it.'
      $('password').select()
    } finally {
      $('unlock').disabled = false
    }
  })
}

function present({ title, name, type, content }) {
  const viewable = VIEWABLE.includes(type)
  const url = URL.createObjectURL(new Blob([content], { type: viewable ? type : 'application/octet-stream' }))
  document.title = title
  $('title').textContent = title
  $('facts').textContent = `${name} · ${size(content.length)}`
  $('save').href = url
  $('save').download = name
  $('view').hidden = !viewable
  $('view').href = url
  if (type.startsWith('image/') && viewable) {
    $('picture').src = url
    $('picture').alt = title
    $('picture').hidden = false
  }
  show('document')
}

start().catch(() => fail('The document did not load', 'Check your connection and reload the page.'))

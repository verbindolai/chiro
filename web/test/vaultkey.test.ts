// The vault's key in the browser (src/vaultkey.ts): the recovery key's two forms are one key,
// a wrap opens only with its passkey's secret, and a file the server's age library wrote opens
// here. Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { Encrypter } from 'age-encryption'
import { askedWords, decrypt, fromB64url, keyFile, newIdentity, parseKey, recipientOf, toB64url, unwrap, wordsOf, wrap } from '../src/vaultkey.ts'

// A published BIP39 test vector (32 bytes of 0x7f), so no key is written out here.
const WORDS = 'legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth title'

test('a new key is an age identity with 24 words, and both forms give the same key back', async () => {
  const identity = newIdentity()
  assert.match(identity, /^AGE-SECRET-KEY-1[0-9A-Z]{58}$/)
  assert.match(await recipientOf(identity), /^age1[0-9a-z]{58}$/)
  const words = wordsOf(identity)
  assert.equal(words.length, 24)
  assert.equal(parseKey(words.join(' ')), identity)
  assert.equal(parseKey(identity.toLowerCase()), identity)
  assert.notEqual(newIdentity(), identity)
})

test('the words are read as people write them: numbered, on lines, in capitals', () => {
  const identity = parseKey(WORDS)
  const numbered = WORDS.split(' ')
    .map((w, i) => `${i + 1}. ${w.toUpperCase()}`)
    .join('\n')
  assert.equal(parseKey(numbered), identity)
  assert.equal(parseKey(`  ${WORDS.replace(/ /g, ',  ')} `), identity)
})

test('what is not the recovery key is refused, and the reason names the fault', () => {
  const words = WORDS.split(' ')
  assert.throws(() => parseKey(words.slice(0, 23).join(' ')), /24 words; these are 23/)
  assert.throws(() => parseKey([...words.slice(0, 23), 'chiro'].join(' ')), /“chiro” is not on the recovery word list/)
  // Two words swapped: each is a word, the checksum is not theirs.
  assert.throws(() => parseKey([words[23], ...words.slice(1, 23), words[0]].join(' ')), /one is wrong, or they are out of order/)
  assert.throws(() => parseKey(''), /Enter the 24 words/)
  assert.throws(() => parseKey('AGE-SECRET-KEY-1QQQQQQQQ'), /not an age key/)
})

test('the downloaded file is one the age tool reads: comments, then the key', async () => {
  const identity = parseKey(WORDS)
  const recipient = await recipientOf(identity)
  const file = keyFile(identity, recipient, '2031-02-03')
  const lines = file.trimEnd().split('\n')
  assert.equal(lines.at(-1), identity)
  assert.ok(lines.slice(0, -1).every((line) => line.startsWith('#')))
  assert.ok(file.includes(`# public key: ${recipient}`))
  assert.ok(file.includes('# created: 2031-02-03'))
  assert.ok(file.includes(' 1 legal') && file.includes('24 title'))
  assert.equal(parseKey(file), identity)
})

test('the check asks for different words, in order, within the 24', () => {
  for (let i = 0; i < 200; i++) {
    const asked = askedWords(3)
    assert.equal(new Set(asked).size, 3)
    assert.deepEqual(
      asked,
      [...asked].sort((a, b) => a - b),
    )
    assert.ok(asked.every((n) => n >= 1 && n <= 24))
  }
  // The same number drawn twice is drawn again.
  const drawn = [4, 4, 4, 0, 23]
  assert.deepEqual(
    askedWords(3, () => drawn.shift()!),
    [1, 5, 24],
  )
})

test('a wrap opens with its passkey’s secret, for its vault and its passkey only', async () => {
  const identity = parseKey(WORDS)
  const recipient = await recipientOf(identity)
  const secret = crypto.getRandomValues(new Uint8Array(32))
  const salt = toB64url(crypto.getRandomValues(new Uint8Array(32)))
  const wrapped = await wrap(identity, secret, salt, recipient, 'credential-one')
  assert.ok(!JSON.stringify(wrapped).includes(identity))
  assert.equal(fromB64url(wrapped.nonce).length, 12)
  assert.equal(await unwrap(wrapped, secret, salt, recipient, 'credential-one'), identity)

  const other = crypto.getRandomValues(new Uint8Array(32))
  await assert.rejects(unwrap(wrapped, other, salt, recipient, 'credential-one'), /does not open/)
  await assert.rejects(unwrap(wrapped, secret, toB64url(new Uint8Array(32)), recipient, 'credential-one'), /does not open/)
  await assert.rejects(unwrap(wrapped, secret, salt, recipient, 'credential-two'), /does not open/, 'moved to another passkey')
  const elsewhere = await recipientOf(newIdentity())
  await assert.rejects(unwrap(wrapped, secret, salt, elsewhere, 'credential-one'), /does not open/, 'moved to another vault')
  const tampered = { ...wrapped, wrapped: toB64url(fromB64url(wrapped.wrapped).map((b, i) => (i === 3 ? b ^ 1 : b))) }
  await assert.rejects(unwrap(tampered, secret, salt, recipient, 'credential-one'), /does not open/)
  // Two wraps of one key differ: each has its own nonce.
  assert.notDeepEqual(await wrap(identity, secret, salt, recipient, 'credential-one'), wrapped)
})

test('an age file opens with the key it was encrypted to, and with no other', async () => {
  const identity = parseKey(WORDS)
  const encrypter = new Encrypter()
  encrypter.addRecipient(await recipientOf(identity))
  const plain = new TextEncoder().encode('Befund vom 4. März 2031: ohne Auffälligkeiten.')
  const file = await encrypter.encrypt(plain)
  assert.deepEqual(await decrypt(file, identity), plain)
  await assert.rejects(decrypt(file, newIdentity()), /does not open this file/)
})

// A file the server wrote (jagged, in the EncryptionTest of core) to the key of WORDS.
const FROM_SERVER =
  'YWdlLWVuY3J5cHRpb24ub3JnL3YxCi0-IFgyNTUxOSBtZS9ZWWVlK0VucngzN1Q0QWc1bEdpeWxYTDNKNFJ2RmNXNXg3R1RjVWlzCnNzZDlRTV' +
  'RROXQ0ZW4ycEo2TnhNbjFpelFyT1lEQkFDTVFrdEF5bHlQTU0KLS0tIEw5dnhGWm9LSVJoNU9ydTlKOE81Mmlob0QzR0w4blpxc0FqRzV6TkQ1' +
  'OHMK3g9RCFVH39KcARtbd5Bjl6xRbgO1XkFPHUK28CCJgit532Ynr63LwVGF2tgqy6Ewg-b4ia3DR1HdJvMvRD1i5myHxgWFpiLobzQzkC-tvr' +
  'bCn0D3CSqbYYIYRAA'

test('a file the server’s age library wrote opens in the browser', async () => {
  const plain = await decrypt(fromB64url(FROM_SERVER), parseKey(WORDS))
  assert.equal(new TextDecoder().decode(plain), 'Impfbescheinigung, ausgestellt am 20.10.2031 in Musterstadt.')
})

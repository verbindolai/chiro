// Opens a file chiro shared, in the recipient's browser. The format and why it is so:
// core's SharedFile.kt, which writes it.

const MAGIC = 'CHIROSH1'
const text = new TextEncoder()

const fromBase64Url = (s) =>
  Uint8Array.from(atob(s.replaceAll('-', '+').replaceAll('_', '/')), (c) => c.charCodeAt(0))

const json = (bytes) => JSON.parse(new TextDecoder().decode(bytes))

/** What can be read without the key: when the link ends, and whether it takes a password. */
export function readHeader(file) {
  const bytes = new Uint8Array(file)
  if (new TextDecoder().decode(bytes.subarray(0, 8)) !== MAGIC) throw new Error('not a shared file')
  const end = 12 + new DataView(file).getUint32(8)
  const header = json(bytes.subarray(12, end))
  return { expires: new Date(header.expires * 1000), needsPassword: header.rounds > 0, header, end }
}

/** The title, name, type and bytes in [file]; throws when the secret or the password is wrong. */
export async function open(file, secret, password = '') {
  const { header, end } = readHeader(file)
  const salt = fromBase64Url(header.salt)
  let material = fromBase64Url(secret)
  if (header.rounds > 0) {
    const typed = await crypto.subtle.importKey('raw', text.encode(password.normalize('NFC')), 'PBKDF2', false, ['deriveBits'])
    const stretched = await crypto.subtle.deriveBits(
      { name: 'PBKDF2', hash: 'SHA-256', salt, iterations: header.rounds },
      typed,
      256,
    )
    material = new Uint8Array([...material, ...new Uint8Array(stretched)])
  }
  const base = await crypto.subtle.importKey('raw', material, 'HKDF', false, ['deriveKey'])
  const key = await crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt, info: text.encode('chiro share v1') },
    base,
    { name: 'AES-GCM', length: 256 },
    false,
    ['decrypt'],
  )
  const plain = await crypto.subtle.decrypt(
    { name: 'AES-GCM', iv: fromBase64Url(header.nonce), additionalData: new Uint8Array(file, 0, end) },
    key,
    new Uint8Array(file, end),
  )
  const start = 4 + new DataView(plain).getUint32(0)
  return { ...json(new Uint8Array(plain, 4, start - 4)), content: new Uint8Array(plain, start) }
}

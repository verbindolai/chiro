// Where a device's offline copy lies in this browser: one record in IndexedDB, which names the
// copy, holds its wrapped key and its encrypted catalog, and encrypted objects under random names in
// the origin's private file system. Nothing here can read any of it.

export type Bytes = Uint8Array<ArrayBuffer>

/** The one record. What is readable in it says how to unlock, and nothing about the documents. */
export type Head = {
  format: 1
  /** The installation and the vault the copy belongs to, as the server registered them. */
  id: string
  vault: string
  rpId: string
  credential: string
  salt: Bytes
  wrapIv: Bytes
  wrapped: ArrayBuffer
  catalogIv: Bytes
  catalog: ArrayBuffer
}

/** The storage a copy needs. The tests bring one that fails on purpose. */
export interface Disk {
  head(): Promise<Head | undefined>
  /** Replaces the record of the same copy at once; [create] only where there is none. */
  save(head: Head, create?: boolean): Promise<void>
  drop(): Promise<void>
  names(id: string): Promise<string[]>
  write(id: string, name: string, content: ReadableStream<Uint8Array>): Promise<void>
  read(id: string, name: string): Promise<ReadableStream<Uint8Array>>
  remove(id: string, name: string): Promise<void>
  /** Removes every object of every copy. */
  clear(): Promise<void>
}

// Its own database: the share target's service worker opens the other one at a version it knows.
const DB_NAME = 'chiro-offline'
const STORE = 'copy'
const FOLDER = 'chiro-offline'

function open(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DB_NAME, 1)
    request.onupgradeneeded = () => request.result.createObjectStore(STORE)
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error ?? new Error('This browser’s storage could not be opened.'))
  })
}

async function transact<T>(mode: IDBTransactionMode, action: (store: IDBObjectStore, fail: (e: Error) => void) => IDBRequest<T>): Promise<T> {
  const db = await open()
  try {
    return await new Promise<T>((resolve, reject) => {
      // Strict: an object the record names must not outlive the record's own write.
      const tx = db.transaction(STORE, mode, { durability: 'strict' })
      const fail = (e: Error) => {
        reject(e)
        tx.abort()
      }
      const request = action(tx.objectStore(STORE), fail)
      tx.oncomplete = () => resolve(request.result)
      tx.onabort = () => reject(tx.error ?? new Error('This browser’s storage refused the change.'))
    })
  } finally {
    db.close()
  }
}

const absent = (e: unknown) => e instanceof DOMException && e.name === 'NotFoundError'

async function folder(id: string) {
  const root = await navigator.storage.getDirectory()
  return (await root.getDirectoryHandle(FOLDER, { create: true })).getDirectoryHandle(id, { create: true })
}

export const browserDisk: Disk = {
  head: () => transact<Head | undefined>('readonly', (store) => store.get(1)),
  async save(head, create = false) {
    await transact('readwrite', (store, fail) => {
      const current: IDBRequest<Head | undefined> = store.get(1)
      current.onsuccess = () => {
        if (create ? current.result : current.result?.id !== head.id) {
          fail(new Error('The offline copy changed in another tab. Reload the page.'))
        } else store.put(head, 1)
      }
      return current
    })
  },
  async drop() {
    await transact('readwrite', (store) => store.delete(1))
  },
  async names(id) {
    const names: string[] = []
    // Not in every DOM library yet: the entries' names.
    for await (const name of (await folder(id) as unknown as { keys(): AsyncIterable<string> }).keys()) names.push(name)
    return names
  },
  async write(id, name, content) {
    const file = await (await folder(id)).getFileHandle(name, { create: true })
    // The object appears with its content when the stream closes; a stream that fails leaves it empty.
    await content.pipeTo(await file.createWritable())
  },
  async read(id, name) {
    return (await (await (await folder(id)).getFileHandle(name)).getFile()).stream()
  },
  async remove(id, name) {
    await (await folder(id)).removeEntry(name).catch((e: unknown) => {
      if (!absent(e)) throw e
    })
  },
  async clear() {
    const root = await navigator.storage.getDirectory()
    await root.removeEntry(FOLDER, { recursive: true }).catch((e: unknown) => {
      if (!absent(e)) throw e
    })
  },
}

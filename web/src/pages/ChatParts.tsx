import type { AttachedView, ChatItemView } from '../types.ts'
import { FolderName, Link } from '../ui.tsx'

/** Where what keeps a chat from answering is put right: a used-up budget names the page itself. */
export function WhereToFix() {
  return <Link to="/ai">Open AI providers</Link>
}

/** The document a tool call is about, by its title and linked. */
export function DocName({ item }: { item: ChatItemView }) {
  if (!item.doc) return <>a document</>
  return <Link to={`/documents/${item.doc}`}>{item.docTitle ?? 'a document no longer in the vault'}</Link>
}

/** What is attached, by its name as you read it: a document's title, a folder with its number. */
export function Attached({ one }: { one: AttachedView }) {
  return one.kind === 'folder' ? <FolderName path={one.target} /> : <>{one.title ?? 'A document'}</>
}

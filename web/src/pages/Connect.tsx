import { api } from '../api.ts'
import { OTHER_COMPUTER } from '../docs.ts'
import { useLoad } from '../hooks.ts'
import type { CliKey } from '../types.ts'
import { FormPage, PageHeader } from '../ui.tsx'
import { CliKeys, ConnectForm } from './Import.tsx'

/** Where the owner types the code `chiro import --server` shows, which prints this page's address. */
export default function Connect() {
  const keys = useLoad(() => api.get<CliKey[]>('/api/cli/keys'), [])
  return (
    <FormPage
      header={
        <PageHeader
          title="Import from another computer"
          description={
            <>
              Enter the code that <code>chiro import</code> shows there.
            </>
          }
          docs={OTHER_COMPUTER}
        />
      }
    >
      <section className="panel">
        <ConnectForm onAllowed={keys.reload} />
        {keys.data && keys.data.length > 0 && <CliKeys keys={keys.data} onChanged={keys.reload} />}
      </section>
    </FormPage>
  )
}

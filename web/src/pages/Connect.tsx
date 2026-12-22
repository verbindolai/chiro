import { ConnectForm } from './Import.tsx'
import { FormPage, PageHeader } from '../ui.tsx'

/** Where the owner types the code a client CLI shows. */
export default function Connect() {
  return (
    <FormPage
      header={
        <PageHeader
          title="Connect a laptop"
          description={
            <>
              Enter the code that <code>chiro import</code> shows on your laptop. It can then import for 12 hours.
            </>
          }
        />
      }
    >
      <section className="panel">
        <ConnectForm />
      </section>
    </FormPage>
  )
}

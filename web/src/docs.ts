// Links into chiro's published documentation. One place, so a moved section is changed once.

/** The docs site, for everyone who uses chiro. */
const SITE = 'https://verbindolai.github.io/chiro-docs'

/** The docs folder of chiro's repository, with the details for whoever runs the server. */
const DOCS = 'https://github.com/verbindolai/chiro/blob/main/docs'

/** The install guide's section on an https address. The server logs it too (RelyingParty.HTTPS_GUIDE). */
export const HTTPS_GUIDE = `${DOCS}/install.md#4-an-https-address`

/** The reference of every variable chiro reads. */
export const CONFIGURATION = `${DOCS}/configuration.md`

/** `chiro import` from another computer, in the server guide. */
export const OTHER_COMPUTER = `${DOCS}/operations.md#importing-from-another-computer`

/** What the doctor finds, and what to do about it. */
export const DOCTOR = `${DOCS}/operations.md#the-doctor`

/** Getting files back from a backup. */
export const RESTORING = `${DOCS}/operations.md#restoring`

/** What the results of filing hold, and what they never do. */
export const FILING_RESULTS = `${DOCS}/vault-format.md#chiros-own-files`

/** Sections of the docs site, by what they explain. */
export const GUIDE = {
  approvals: `${SITE}/security/gateway#other-reasons-for-an-approval-request`,
  background: `${SITE}/reference/#background-work`,
  backups: `${SITE}/backups#backups`,
  backupSetup: `${SITE}/backups#set-up-a-backup`,
  chat: `${SITE}/search#chat`,
  clients: `${SITE}/connect`,
  documentsAdd: `${SITE}/filing#add-documents`,
  encryption: `${SITE}/security/encryption`,
  encryptionLimits: `${SITE}/security/encryption#what-encryption-doesn-t-protect-against`,
  folders: `${SITE}/vault`,
  folderSettings: `${SITE}/vault#folder-settings`,
  import: `${SITE}/setup#import-an-existing-folder`,
  injection: `${SITE}/security/injection#if-a-document-was-flagged`,
  lostDevice: `${SITE}/security/encryption#if-you-lose-a-device`,
  deviceMirrors: `${SITE}/backups#device-mirrors`,
  masterKey: `${SITE}/install#create-the-master-key`,
  mirrors: `${SITE}/backups#mirrors`,
  passkeys: `${SITE}/setup#passkeys`,
  policySettings: `${SITE}/security/tiers#other-settings`,
  plans: `${SITE}/filing#plans`,
  providers: `${SITE}/search#what-is-sent-to-a-provider`,
  redaction: `${SITE}/security/tiers#set-up-redaction`,
  restore: `${SITE}/backups#test-a-restore`,
  rules: `${SITE}/security/tiers#rules`,
  semanticSearch: `${SITE}/search#search-by-meaning`,
  services: `${SITE}/reference/#optional-services`,
  tiers: `${SITE}/security/tiers`,
  trash: `${SITE}/filing#trash`,
  withoutChiro: `${SITE}/security/encryption#open-a-document-without-chiro`,
  writeBack: `${SITE}/backups#write-back`,
}

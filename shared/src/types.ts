/**
 * Types shared between the portal server and web client.
 */

// ---------------------------------------------------------------------------
// LDAP schema
// ---------------------------------------------------------------------------

/** Where a schema element came from. */
export type SchemaSource = 'server' | 'custom';

export interface AttributeTypeDef {
  oid: string;
  /** All NAMEs of the attribute type; the first is the primary name. */
  names: string[];
  desc?: string;
  sup?: string;
  equality?: string;
  ordering?: string;
  substr?: string;
  syntax?: string;
  singleValue: boolean;
  collective?: boolean;
  noUserModification: boolean;
  obsolete?: boolean;
  usage?: 'userApplications' | 'directoryOperation' | 'distributedOperation' | 'dSAOperation';
  source: SchemaSource;
  /** Portal-only display hint, never sent to the directory. */
  displayName?: string;
}

export type ObjectClassKind = 'STRUCTURAL' | 'AUXILIARY' | 'ABSTRACT';

export interface ObjectClassDef {
  oid: string;
  names: string[];
  desc?: string;
  sup: string[];
  kind: ObjectClassKind;
  must: string[];
  may: string[];
  obsolete?: boolean;
  source: SchemaSource;
  displayName?: string;
}

export interface SchemaSnapshot {
  attributeTypes: AttributeTypeDef[];
  objectClasses: ObjectClassDef[];
  /** ISO timestamp of the last successful pull from the directory, if any. */
  fetchedAt?: string;
  /** DN of the subschema subentry the server schema was read from. */
  subschemaDn?: string;
}

/** Portal-side overrides/extensions layered on top of the server schema. */
export interface CustomSchema {
  attributeTypes: AttributeTypeDef[];
  objectClasses: ObjectClassDef[];
}

// ---------------------------------------------------------------------------
// Forms
// ---------------------------------------------------------------------------

/** Free text (single line or multi-line) or drop down. */
export type FieldWidget = 'text' | 'textarea' | 'dropdown';

export type TextFormat = 'plain' | 'email' | 'phone' | 'url' | 'number' | 'dn' | 'date';

export interface OptionItem {
  value: string;
  label?: string;
  /** Second line shown under the label (directory searches with a description attribute). */
  description?: string;
}

/** Options of a drop down; {@code truncated}: more matched than the limit (keep typing). */
export interface OptionPage {
  options: OptionItem[];
  truncated: boolean;
  /** The LDAP filter used (only when testing settings in the form editor). */
  filter?: string;
}

export type DirectorySearchMode = 'list' | 'search';
export type DirectorySearchMatch = 'contains' | 'startsWith' | 'exact';

export type DropdownSource =
  | { type: 'static'; options: OptionItem[] }
  | {
      type: 'ldap';
      /** Search base; must be a valid DN. */
      baseDn: string;
      scope: 'one' | 'sub';
      filter: string;
      /** Attribute whose value is stored ("dn" means the entry DN). */
      valueAttribute: string;
      /** Attribute shown to the user. */
      labelAttribute: string;
      /** "list" (default): load the options up front; "search": query the directory as the user types. */
      mode?: DirectorySearchMode;
      /** Attributes typed text is matched against (default: the label, and the stored value). */
      searchAttributes?: string[];
      /** How typed words match (default "contains"). */
      match?: DirectorySearchMatch;
      /** Characters needed before searching (default 2 in search mode). */
      minChars?: number;
      /** Most options returned (default 25 when searching, 500 for a list). */
      limit?: number;
      /** Attribute to sort by (default: the label). */
      sortAttribute?: string;
      /** Attribute shown as a second line under each option. */
      descriptionAttribute?: string;
      /** Label built from attributes, e.g. "{cn} ({mail})"; overrides labelAttribute. */
      labelTemplate?: string;
      /** Seconds results are reused (default 30; 0 always asks the directory). */
      cacheSeconds?: number;
    };

export interface FormField {
  id: string;
  /** LDAP attribute name. */
  attribute: string;
  label: string;
  helpText?: string;
  widget: FieldWidget;
  /** Whether the attribute accepts multiple values in this form. */
  multiValued: boolean;
  required: boolean;
  /** Displayed but never written through this form. */
  readOnly: boolean;
  /** When true, a user may edit this field on their own entry from the "My profile" page. */
  selfEditable: boolean;
  /** Free-text validation. */
  format?: TextFormat;
  pattern?: string;
  maxLength?: number;
  placeholder?: string;
  /** Drop-down configuration (required when widget === 'dropdown'). */
  dropdown?: DropdownSource;
  /** For drop downs: permit values that are not in the option list. */
  allowCustomValues?: boolean;
  /** Optional section heading used to group fields visually. */
  section?: string;
  defaultValues?: string[];
}

export interface FormDefinition {
  id: string;
  name: string;
  description?: string;
  /** Object classes written to new entries. */
  objectClasses: string[];
  /** Attribute used as the RDN when creating entries (must be a field). */
  rdnAttribute: string;
  fields: FormField[];
  createdAt: string;
  updatedAt: string;
}

// ---------------------------------------------------------------------------
// Directory definitions
// ---------------------------------------------------------------------------

export type DefinitionMode = 'readwrite' | 'readonly';

export type AccessLevel = 'none' | 'read' | 'write';

/**
 * How to locate the logged-in user's entry inside a definition.
 *  - `dn`: the entry DN equals the user's DN.
 *  - `attribute`: entry[entryAttribute] equals user[userAttribute]
 *    (userAttribute "dn" means the user's DN, which is useful for member/owner style links).
 */
export type SelfMatch =
  | { type: 'none' }
  | { type: 'dn' }
  | { type: 'attribute'; entryAttribute: string; userAttribute: string };

/**
 * What an administrator is told about every definition whatever the licensed features: which
 * there are, what they are called and where they are, not their form, filter or lists.
 */
export type DefinitionName = Pick<DirectoryDefinition, 'id' | 'slug' | 'name' | 'icon' | 'directory' | 'baseDn' | 'mode' | 'everyoneCanRead'>;

export interface DirectoryDefinition {
  id: string;
  name: string;
  slug: string;
  description?: string;
  formId: string;
  /** Namespace this definition is scoped to. All operations are confined below it. */
  baseDn: string;
  scope: 'one' | 'sub';
  /** Extra LDAP filter ANDed with the form's object classes. */
  filter?: string;
  /** `readonly` definitions act as white pages: nobody can write through them. */
  mode: DefinitionMode;
  /** Grants read access to every authenticated user (typical for white pages). */
  everyoneCanRead: boolean;
  /** Columns shown in list views. */
  listAttributes: string[];
  /** Attributes matched by the quick search box. */
  searchAttributes: string[];
  /** Attribute used as the entry's display title. */
  titleAttribute: string;
  /** Allowed parent containers for new entries (defaults to baseDn). */
  createContainers: string[];
  selfMatch: SelfMatch;
  icon?: string;
  createdAt: string;
  updatedAt: string;
  /**
   * The LDAP directory (its id) the definition reads and writes. Definitions saved before there
   * were several directories have `default`, which also stands for the first configured one.
   */
  directory?: string;
  /** Self-service group access, for definitions of groups. */
  groups?: GroupAccess;
  /** Entries that end on a date their sponsor can extend (contractors, guests). */
  expiry?: EntryExpiry;
}

/** The form's date field holding the end date, and its DN field naming the sponsor. */
export interface EntryExpiry {
  dateAttribute?: string;
  sponsorAttribute?: string;
  /** Days before the end date the sponsor is told, daily (default 14). */
  warnDays?: number;
  /** The latest a sponsor may move the end date, in days from today (default 180). */
  maxExtensionDays?: number;
}

/** An entry with an end date the signed-in user sponsors. */
export interface SponsoredEntry {
  definitionId: string;
  definitionName: string;
  dn: string;
  name: string;
  endDate?: string;
  daysLeft: number;
  /** The latest date the sponsor may set. */
  latestDate: string;
}

/**
 * Self-service group access for a definition of groups: people of its LDAP directory look the
 * groups up and ask to join; owners (the owner attribute) and editors decide.
 */
export interface GroupAccess {
  enabled: boolean;
  /** The form's member field (none: the first of member, uniqueMember, memberUid). */
  memberAttribute?: string;
  /** DN-valued attribute naming who approves (none: owner). */
  ownerAttribute?: string;
  /** Only groups matching this LDAP filter take requests. */
  requestFilter?: string;
  requireReason: boolean;
  allowLeave: boolean;
  /** A group's owners may add and remove its owners on the group page (default: off). */
  ownersManageOwners?: boolean;
  /** Days after which an open request nobody answered is closed as expired (none or 0: never). */
  requestExpiryDays?: number;
  /** Groups matching this LDAP filter (and taking requests) are joined at once, without approval. */
  openFilter?: string;
  /** The longest membership the portal grants, in days (none: no limit, an end date is optional). */
  maxMembershipDays?: number;
  /**
   * The DN-valued attribute of an organizational unit (or other container) naming its owners, who
   * create and delete the groups directly in it (none: nobody does; there is no default).
   */
  containerOwnerAttribute?: string;
}

export interface GroupDirectory {
  id: string;
  name: string;
  slug: string;
  icon?: string;
  requireReason: boolean;
  allowLeave: boolean;
  /** The longest membership the portal grants here, in days (none: no limit). */
  maxMembershipDays?: number | null;
}

export interface GroupSummary {
  definitionId: string;
  definitionName: string;
  dn: string;
  name: string;
  description?: string;
  member: boolean;
  owner: boolean;
  canManage: boolean;
  requestable: boolean;
  /** Can be joined at once, without approval. */
  open: boolean;
  pendingRequestId?: string;
  /** The last day (`yyyy-MM-dd`, UTC) of the user's membership, when it was granted for a limited time. */
  memberUntil?: string | null;
}

export interface GroupList {
  groups: GroupSummary[];
  truncated: boolean;
}

/** A person or group named by a group: `value` is what the attribute holds. */
export interface GroupPerson {
  value: string;
  dn?: string;
  name: string;
}

export interface GroupDetail {
  group: GroupSummary;
  owners: GroupPerson[];
  moreOwners: boolean;
  /** Null when the directory returned the members in part (very large groups). */
  memberCount: number | null;
  memberAttribute: string;
  requireReason: boolean;
  allowLeave: boolean;
  /** Open requests (for those who manage the group). */
  pendingRequests: number;
  /** The viewer may add and remove the group's owners. */
  canManageOwners: boolean;
  /** The longest membership the portal grants here, in days (none: no limit). */
  maxMembershipDays?: number | null;
  /** The viewer owns the organizational unit the group is directly in, and may delete the group. */
  canDelete: boolean;
}

/** An organizational unit (or other container) the user owns: they may create groups directly in it. */
export interface GroupContainer {
  definitionId: string;
  definitionName: string;
  dn: string;
  name: string;
}

/**
 * The form of a new group, for the owner of an organizational unit. `prefill`: the values (by
 * attribute, lower case) the group gets unless the creator gives others: the creator as its
 * owner and, where a member is required, its first member.
 */
export interface NewGroupForm {
  form: FormDefinition;
  prefill: Record<string, string[]>;
}

export interface CreatedGroup {
  definitionId: string;
  dn: string;
  name: string;
}

/** A member as the group's owners see it: `until` is the membership's last day (`yyyy-MM-dd`, UTC), if it has one. */
export interface GroupMember extends GroupPerson {
  until?: string | null;
}

/** A pasted list of people, looked up for a group's owners before they add them. */
export interface GroupPeopleResolved {
  /** Lines that name one person: `value` is what the member attribute holds; `member`: already in the group. */
  found: { line: string; value: string; dn?: string; name: string; member: boolean }[];
  /** Lines nobody matches. */
  notFound: string[];
  /** Lines several people match, with their names (the first few). */
  ambiguous: { line: string; matches: string[] }[];
}

export interface GroupMemberPage {
  items: GroupMember[];
  total: number;
  page: number;
  pageSize: number;
  partial: boolean;
}

export type AccessRequestStatus = 'pending' | 'approved' | 'rejected' | 'cancelled' | 'expired';

export interface AccessRequest {
  id: string;
  definitionId: string;
  groupDn: string;
  groupName: string;
  requester: string;
  requesterDn?: string;
  requesterName?: string;
  member: string;
  reason?: string;
  status: AccessRequestStatus;
  createdAt: string;
  decidedAt?: string;
  decidedBy?: string;
  decidedByName?: string;
  note?: string;
  /** Governed mode: the request's id in the governance console, and its state there as last read. */
  governanceId?: string;
  governanceState?: string;
  /** For an expired request: the days it waited without an answer. */
  expiredAfterDays?: number;
  /** The last day (`yyyy-MM-dd`, UTC) of the access asked for; none: no end asked. */
  until?: string;
  /** The end date an approval gave the membership; none: no end. */
  grantedUntil?: string;
}

export interface AccessRequestView {
  request: AccessRequest;
  definitionName?: string;
  canDecide: boolean;
  /** Governed mode: where the request is followed in the governance console. */
  governanceUrl?: string;
}

/** A page of a group's past requests (decided, withdrawn, expired), newest first. */
export interface GroupRequestHistory {
  items: AccessRequestView[];
  total: number;
  page: number;
  pageSize: number;
}

/** Several requests decided together: each on its own, with the reason for those that were not. */
export interface AccessDecisions {
  results: { id: string; ok: boolean; status?: AccessRequestStatus | null; error?: string | null; code?: number | null }[];
  decided: number;
  failed: number;
}

export interface GroupRequestSummary {
  toReview: number;
  myPending: number;
}

// ---------------------------------------------------------------------------
// Permissions
// ---------------------------------------------------------------------------

export type SubjectType = 'user' | 'group';

export interface PermissionGrant {
  id: string;
  definitionId: string;
  subjectType: SubjectType;
  /** Username for users, group DN for groups. */
  subject: string;
  /** Friendly name for display only. */
  subjectLabel?: string;
  access: Exclude<AccessLevel, 'none'>;
  createdAt: string;
  /** The LDAP directory the subject (user or group) is in; absent: the definition's. */
  directory?: string;
}

// ---------------------------------------------------------------------------
// Directory entries & sessions
// ---------------------------------------------------------------------------

/** Attribute names are lower-cased; values are always arrays of strings. */
export type EntryAttributes = Record<string, string[]>;

export interface DirectoryEntry {
  dn: string;
  attributes: EntryAttributes;
  /**
   * The version of the values, on an entry read whole (an ETag of the same value is sent too).
   * An API client sends it back as If-Match so a save made from an older read is refused.
   */
  version?: string;
}

export interface EntryListResponse {
  entries: DirectoryEntry[];
  total: number;
  page: number;
  pageSize: number;
  /**
   * True when more entries matched than the portal sorts itself (a directory without server-side
   * sort and virtual list view): total is then how many were read and sorted.
   */
  truncated: boolean;
}

export interface SessionUser {
  username: string;
  dn: string;
  displayName: string;
  mail?: string;
  groups: string[];
  isAdmin: boolean;
  /** How the user signed in. */
  authMethod?: 'password' | 'x509' | 'oidc' | 'saml';
  /** Subject DN of the client certificate, for certificate sign-ins. */
  certificateSubject?: string;
  /** The LDAP directory (its id) the user signed in to: a user is (directory, DN). */
  directory?: string;
}

/** Definition as seen by a specific user, including their effective access. */
export interface DefinitionSummary extends DirectoryDefinition {
  access: AccessLevel;
  formName?: string;
}

export interface SelfEntryResult {
  definition: DefinitionSummary;
  form: FormDefinition;
  entries: DirectoryEntry[];
  /** Fields the user may edit on their own entry. */
  editableFields: string[];
  error?: string;
}

/** An LDAP directory a user can sign in to. */
export interface DirectoryOption {
  id: string;
  name: string;
}

/**
 * A configured LDAP directory as administrators see it (read only: configured in the environment).
 * `servers` are tried in order (failover) or in turn (round-robin); `currentServer` is the one the
 * latest connection went to; `reachable` is absent when not checked (disabled directories).
 */
export interface LdapDirectoryStatus {
  id: string;
  name: string;
  primary: boolean;
  servers: string[];
  serverSelection: 'failover' | 'round-robin';
  currentServer?: string;
  reachable?: boolean;
  error?: string;
  /** False when the license doesn't include multiple directories (only the first is then in use). */
  enabled: boolean;
  baseDn: string;
  x509: boolean;
  sso: boolean;
}

export interface LdapDirectoryListing {
  directories: LdapDirectoryStatus[];
  multiDirectoryLicensed: boolean;
  /** Why some directories are disabled. */
  notice?: string;
}

/** A single sign-on provider offered on the login page; the browser navigates to {@link url}. */
export interface SsoOption {
  id: string;
  label: string;
  url: string;
}

export interface ServerInfo {
  mode: 'ldap' | 'memory';
  /** Administrators only. */
  ldapUrl?: string;
  /** Signed-in users only. */
  baseDn?: string;
  connected: boolean;
  /** Why the directory doesn't answer: administrators only. */
  error?: string;
  version: string;
  /** Sign-in methods offered by the server. */
  auth?: {
    password: boolean;
    x509: boolean;
    x509AutoLogin: boolean;
    sso?: SsoOption[];
    /** The directories to sign in to with a password, when there is more than one (the login page then asks which). */
    directories?: DirectoryOption[];
  };
  /** Text shown on the login page, e.g. demo credentials. */
  loginHint?: string;
  /** Fixed banner shown at the top and bottom of every page (absent when disabled). */
  banner?: { text: string; foreground: string; background: string };
  /**
   * The notice-and-consent banner to acknowledge before signing in (absent when disabled). Plain
   * text: blank lines separate paragraphs, and lines starting with "- " are list items.
   */
  consent?: { title: string; text: string };
}

/**
 * The portal's features in the ENS license catalog (product "directory-portal"); the backend's
 * LicensedFeature enum has the same ids.
 */
export type LicensedFeatureId =
  | 'directory-editor'
  | 'form-builder'
  | 'self-service-profile'
  | 'white-pages'
  | 'smart-card-sign-in'
  | 'metrics'
  | 'data-analysis'
  | 'schema-transfer'
  | 'multi-directory';

/** FULL: features as licensed. READ_ONLY: reading only (expired). UNLICENSED: only sign-in and the license screen. */
export type LicenseMode = 'FULL' | 'READ_ONLY' | 'UNLICENSED';

export type LicenseState =
  | 'VALID'
  | 'GRACE'
  | 'EXPIRED'
  | 'RELEASE_NOT_COVERED'
  | 'NOT_YET_VALID'
  | 'WRONG_PRODUCT'
  | 'WRONG_INSTALLATION'
  | 'SUPERSEDED'
  | 'MISSING'
  | 'INVALID';

/** GET /api/license (any signed-in user; `details` for administrators only). */
export interface LicenseStatus {
  product: string;
  mode: LicenseMode;
  state: LicenseState;
  /** One sentence about the license, for the license screen and banners. */
  message: string;
  /** Show the evaluation banner on every page. */
  evaluation: boolean;
  /** Administrators: show a renewal reminder, `daysLeft` days before the license (or its grace) ends. */
  renewalWarning?: boolean;
  daysLeft?: number;
  /** Every catalog feature, and whether it can be used now. */
  features: { id: LicensedFeatureId; label: string; description: string; enabled: boolean }[];
  details?: LicenseDetails;
  /**
   * Show the license page's entry in the navigation menu (ENS_LICENSE_MENU_VISIBLE). Only `false`
   * hides it (absent from older servers: shown). The page itself, and the links to it while no
   * license is in effect or it is expiring or read-only, stay either way.
   */
  menuVisible?: boolean;
}

export interface LicenseDetails {
  /** This installation's id, for binding a license to it on the ENS portal. */
  installationId?: string;
  /** Why the installation id could not be read or created (state directory not writable). */
  installationIdError?: string;
  /** Where the license file lives on the server. */
  file: string;
  licenseId?: string;
  revision?: number;
  licensee?: string;
  email?: string;
  edition?: 'evaluation' | 'pilot' | 'subscription' | 'perpetual' | string;
  support?: string;
  issuedAt?: string;
  notBefore?: string;
  /** Absent for a perpetual license. */
  expiresAt?: string;
  graceDays?: number;
  maintenanceUntil?: string;
  /** The installation id the license is bound to, if any. */
  boundTo?: string;
  /** Licensed size; shown, not counted (`used` is absent). */
  size?: { quantity: number; unit: string; used?: number; usage?: string };
  /**
   * Present while licenses are checked as of an earlier time than the server's clock, because the
   * latest time the installation recorded (by a clock that ran ahead) is more than a day ahead of
   * it. Reset with POST /api/admin/license/clock-reset once the clock is right.
   */
  clock?: { recorded: string; checkedAs: string };
}

/** POST /api/admin/license/clock-reset: the recorded time was lowered (409 when there was nothing to reset). */
export interface LicenseClockResetResult {
  reset: boolean;
  recorded: string;
  now: string;
  message: string;
  license: LicenseStatus;
}

/** POST /api/admin/license: the license was installed (refusals are 400 errors saying why). */
export interface LicenseInstallResult {
  installed: boolean;
  message: string;
  license: LicenseStatus;
}

export interface SubjectSearchResult {
  type: SubjectType;
  id: string;
  label: string;
  dn: string;
}

export interface ApiError {
  error: string;
  details?: Record<string, string>;
}

/** Outcome of an audited action: refused by the portal's checks (denied), or failed (directory, credentials, errors). */
export type AuditOutcome = 'success' | 'failure' | 'denied';
export type AuditSeverity = 'info' | 'notice' | 'warning' | 'alert';
export type AuditCategory =
  | 'authentication'
  | 'authorization'
  | 'account'
  | 'configuration'
  | 'data'
  | 'license'
  | 'system'
  | 'audit';

/**
 * One audit event in the shared ENS format ens-audit/1 (every field present; null where it doesn't
 * apply). Changes are recorded in `details` as "<field>.old" and "<field>.new"; secrets as "[redacted]".
 */
export interface AuditEvent {
  schema: 'ens-audit/1';
  id: string;
  seq: number;
  /** UTC, ISO-8601 with milliseconds. */
  time: string;
  product: string;
  version: string;
  host: string;
  installationId: string | null;
  category: AuditCategory;
  /** Stable dotted id, e.g. "entry.update", "auth.login", "grant.revoke". */
  action: string;
  outcome: AuditOutcome;
  severity: AuditSeverity;
  actor: { type: 'user' | 'service' | 'system' | 'anonymous'; id: string | null; name: string | null; roles: string[] };
  source: { ip: string | null; userAgent: string | null } | null;
  target: { type: string | null; id: string | null; name: string | null } | null;
  reason: string | null;
  details: Record<string, string | number | boolean | null>;
  requestId: string | null;
  session: string | null;
  prevHash: string;
  hash: string;
}

export interface AuditPage {
  events: AuditEvent[];
  total: number;
  page: number;
  pageSize: number;
  /** Stored events read for this search; `truncated` when the scan limit stopped it. */
  scanned: number;
  truncated: boolean;
  headSeq: number;
  oldestSeq: number | null;
  oldestTime: string | null;
  /**
   * False when the server stopped counting a few pages past this one (asked with
   * `exactTotal=false`): `total` is then a lower bound. Missing from older servers, whose total
   * is always exact.
   */
  totalExact?: boolean;
  /**
   * Set when `truncated`: the seq to pass as `beforeSeq` to search the next stretch of history
   * (events below it). Missing from older servers.
   */
  continueBefore?: number | null;
  /**
   * True when a search by target DN could not read every recorded rename in time, so events under
   * an earlier or later name of the entry may be missing; a later search has them.
   */
  renamesIncomplete?: boolean;
}

export interface AuditActions {
  categories: AuditCategory[];
  outcomes: AuditOutcome[];
  severities: AuditSeverity[];
  actions: { action: string; category: AuditCategory }[];
}

export interface AuditVerification {
  intact: boolean;
  brokenSeq: number | null;
  problem: string | null;
  /** The first retained event (not seq 1 after pruning: its prevHash is accepted as given). */
  anchorSeq: number | null;
  anchorIsGenesis: boolean;
  lastSeq: number | null;
  checked: number;
  unreadableLines: number;
  message: string;
  verifiedAt: string;
}

export interface AuditOutputStatus {
  output: 'stdout' | 'file' | 'splunk' | 'syslog';
  enabled: boolean;
  background: boolean;
  destination: string | null;
  lastDeliveredSeq: number | null;
  lastDeliveredAt: string | null;
  backlog: number | null;
  lastError: string | null;
  lastErrorAt: string | null;
  failingSince: string | null;
  /** stdout and file: events not written since the server started because the output was blocked; null for the others. */
  dropped?: number | null;
}

export interface AuditStatus {
  outputs: AuditOutputStatus[];
  /** 0 keeps everything. */
  retentionDays: number;
  headSeq: number;
  oldestSeq: number | null;
  oldestTime: string | null;
  store: string;
  writer: string;
}

/** A token for the SIEM pull API (GET /api/audit/events). The value is only shown once, when created. */
export interface AuditToken {
  id: string;
  name: string;
  prefix: string;
  createdBy: string;
  createdAt: string;
  /** Tokens expire; one made before expiry dates existed expires 90 days after the upgrade. */
  expiresAt: string | null;
  lastUsedAt: string | null;
  revokedAt: string | null;
  revokedBy: string | null;
  status: 'active' | 'expired' | 'revoked';
  active: boolean;
}

// ---------------------------------------------------------------------------
// Integrations: API tokens, webhooks
// ---------------------------------------------------------------------------

export type ApiTokenStatus = 'active' | 'expired' | 'revoked';

/** An integration API token (/api/v1), as administrators see it: never its value or hash. */
export interface ApiToken {
  id: string;
  name: string;
  prefix: string;
  scopes: string[];
  /** Empty: every directory its creator can reach. */
  definitionIds: string[];
  createdBy: string;
  createdAt: string;
  expiresAt: string;
  rateLimitPerMinute: number | null;
  lastUsedAt: string | null;
  revokedAt: string | null;
  revokedBy: string | null;
  status: ApiTokenStatus;
}

export interface ApiTokenSettings {
  scopes: { id: string; description: string }[];
  maxTokenDays: number;
  defaultRateLimitPerMinute: number;
}

export interface Webhook {
  id: string;
  name: string;
  url: string;
  events: string[];
  definitionIds: string[];
  enabled: boolean;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface WebhookInput {
  name: string;
  url: string;
  events: string[];
  definitionIds: string[];
  enabled: boolean;
}

export interface WebhookSettings {
  enabled: boolean;
  eventTypes: string[];
  allowedHosts: string[];
  maxAttempts: number;
}

export interface WebhookDelivery {
  id: string;
  eventId: string;
  eventType: string;
  status: 'pending' | 'delivered' | 'failed';
  attempts: number;
  createdAt: string;
  lastAttemptAt: string | null;
  lastStatus: number | null;
  lastError: string | null;
  deliveredAt: string | null;
  nextAttemptAt: string | null;
  payload: string;
}

// ---------------------------------------------------------------------------
// Import, export and group members
// ---------------------------------------------------------------------------

export interface ImportRow {
  /** CSV line or LDIF record number. */
  row: number;
  dn: string | null;
  operation: 'create' | 'update' | 'unchanged' | 'error';
  attributes: string[];
  error: string | null;
  details: Record<string, string> | null;
  /** LDIF attributes that are not fields of the directory's form. */
  ignored: string[];
}

export interface ImportResult {
  format: 'csv' | 'ldif';
  mode: 'create' | 'update' | 'upsert';
  dryRun: boolean;
  total: number;
  created: number;
  updated: number;
  unchanged: number;
  failed: number;
  rows: ImportRow[];
}

export interface GroupMembers {
  dn: string;
  attribute: string;
  members: string[];
}

export interface MembershipChangeResult {
  dn: string;
  attribute: string;
  added: string[];
  removed: string[];
  /** The directory returned the group's members in ranges: the values were sent as requested. */
  partial: boolean;
}

// ---------------------------------------------------------------------------
// Metrics
// ---------------------------------------------------------------------------

export type MetricKind = 'count' | 'distribution' | 'completeness' | 'timeline' | 'numeric';
export type ChartType = 'stat' | 'bar' | 'column' | 'stacked' | 'donut' | 'line' | 'area' | 'table';
export type ValueTransform =
  | 'none'
  | 'lowercase'
  | 'uppercase'
  | 'emailDomain'
  | 'dnRdn'
  | 'dnParent'
  | 'prefix'
  | 'regex'
  | 'year'
  | 'quarter'
  | 'month'
  | 'week'
  | 'day';
export type TimeBucket = 'day' | 'week' | 'month' | 'quarter' | 'year';
export type WidgetWidth = 'third' | 'half' | 'two-thirds' | 'full';

/**
 * One chart or statistic: a source directory (plus an optional extra filter), what to measure,
 * and how to draw it. Unused options are omitted.
 */
export interface MetricWidget {
  id?: string;
  title: string;
  description?: string;
  definitionId: string;
  filter?: string;
  kind: MetricKind;
  /** distribution, timeline, numeric ("dn" is the entry DN). */
  attribute?: string;
  transform?: ValueTransform;
  /** prefix: number of characters; regex: pattern (first group is used). */
  transformArg?: string;
  /** distribution: second attribute, drawn as stacked segments. */
  splitBy?: string;
  splitTransform?: ValueTransform;
  /** completeness: attributes to check (default: every form field). */
  attributes?: string[];
  /** distribution: top N (rest folded into "Other"); timeline: last N periods. */
  limit?: number;
  /** distribution: count entries without a value as "(none)" (default true). */
  includeMissing?: boolean;
  sort?: 'count' | 'label';
  bucket?: TimeBucket;
  cumulative?: boolean;
  /** numeric: the values themselves, or how many values each entry has. */
  measure?: 'values' | 'valueCount';
  bins?: number;
  chart: ChartType;
  width?: WidgetWidth;
}

export interface MetricRow {
  key: string;
  label: string;
  value: number;
  /** value / total (numeric: / number of values). */
  share?: number;
  other?: boolean;
  missing?: boolean;
}

export interface MetricSeries {
  key: string;
  label: string;
  other?: boolean;
  missing?: boolean;
}

export interface MetricStats {
  count: number;
  min?: number;
  max?: number;
  mean?: number;
  median?: number;
  p90?: number;
  sum?: number;
  invalid: number;
  missing: number;
}

export interface MetricResult {
  kind: MetricKind;
  /** Entries scanned. */
  total: number;
  truncated: boolean;
  computedAt: string;
  rows?: MetricRow[];
  series?: MetricSeries[];
  /** matrix[row][series] counts for split distributions. */
  matrix?: number[][];
  distinctValues?: number;
  stats?: MetricStats;
  warnings?: string[];
}

/** A widget's result, or why it could not be computed. */
export interface MetricOutcome {
  result?: MetricResult;
  error?: string;
  details?: Record<string, string>;
  forbidden?: boolean;
}

export interface Dashboard {
  id: string;
  name: string;
  description?: string;
  shared: boolean;
  widgets: MetricWidget[];
  createdAt: string;
  updatedAt: string;
}

export interface DashboardSummary {
  id: string;
  name: string;
  description?: string;
  shared: boolean;
  widgets: number;
  updatedAt: string;
}

export interface AttributeChoice {
  attribute: string;
  label: string;
  /** form field, list column, operational timestamp, schema attribute (admins) or the entry DN. */
  source: 'form' | 'list' | 'operational' | 'schema' | 'dn';
  multiValued: boolean;
  widget?: FieldWidget;
  format?: TextFormat;
}

export interface MetricSource {
  id: string;
  name: string;
  slug: string;
  icon?: string;
  description?: string;
  attributes: AttributeChoice[];
}

export interface DirectorySummaryRow {
  id: string;
  name: string;
  slug: string;
  icon?: string;
  count?: number;
  truncated: boolean;
  error?: string;
}

export interface OverviewResponse {
  definition: { id: string; name: string; slug: string; icon?: string; description?: string };
  widgets: MetricWidget[];
  results: Record<string, MetricOutcome>;
}

// ---------------------------------------------------------------------------
// Analysis
// ---------------------------------------------------------------------------

export type AnalysisType = 'compare' | 'quality';

export interface AnalysisSource {
  definitionId: string;
  filter?: string;
  label?: string;
  /** compare: attribute that identifies the same object in every source. */
  keyAttribute?: string;
}

export interface AttributeMapping {
  label?: string;
  /** One attribute for all sources, or one per source. */
  attributes: string[];
}

export interface CompareOptions {
  attributes: AttributeMapping[];
  ignoreCase: boolean;
  normalizeWhitespace: boolean;
  ignoreOrder: boolean;
  keyIgnoreCase: boolean;
}

export type RuleType = 'required' | 'singleValue' | 'unique' | 'pattern' | 'format' | 'allowedValues' | 'length' | 'dnExists';
export type RuleFormat = 'email' | 'phone' | 'url' | 'number' | 'integer' | 'date' | 'dn';
export type Severity = 'error' | 'warning';

export interface QualityRule {
  id?: string;
  attribute: string;
  type: RuleType;
  pattern?: string;
  format?: RuleFormat;
  values?: string[];
  min?: number;
  max?: number;
  /** unique: within each source, or across all sources. */
  scope?: 'source' | 'all';
  ignoreCase?: boolean;
  severity?: Severity;
  description?: string;
}

export interface QualityOptions {
  /** Also check every form field's rules (required, single value, format, pattern, options). */
  formRules: boolean;
  rules: QualityRule[];
}

export interface AnalysisLastRun {
  at: string;
  by: string;
  entries: number;
  issues: number;
  summary: string;
}

export interface AnalysisDefinition {
  id: string;
  name: string;
  description?: string;
  type: AnalysisType;
  sources: AnalysisSource[];
  compare?: CompareOptions;
  quality?: QualityOptions;
  createdAt: string;
  updatedAt: string;
  lastRun?: AnalysisLastRun;
}

export type AnalysisInput = Pick<AnalysisDefinition, 'name' | 'description' | 'type' | 'sources' | 'compare' | 'quality'>;

export interface AnalysisSourceStats {
  label: string;
  definitionId: string;
  definitionName: string;
  entries: number;
  truncated: boolean;
  keyed?: number;
  missingKey?: number;
  duplicateKeys?: number;
}

export interface CompareRow {
  key: string;
  status: 'missing' | 'different' | 'duplicate';
  duplicate?: boolean;
  /** Per source, among the entries read: for a source larger than the scan limit (its `truncated`), false is "not checked". */
  present: boolean[];
  /** DNs per source (null where absent). */
  dns: (string[] | null)[];
  differences?: { label: string; values: (string[] | null)[] }[];
}

export interface CompareResult {
  sources: AnalysisSourceStats[];
  summary: {
    keys: number;
    inAll: number;
    identical: number;
    different: number;
    partial: number;
    onlyIn: number[];
    duplicates: number;
    /** Keys not found only in sources larger than the scan limit: neither missing nor listed. Absent when none. */
    unchecked?: number | null;
  };
  attributes: { label: string; attributes: string[]; differences: number }[];
  /** Not sent by the API: fetched a page at a time (see FindingsPage). */
  rows?: CompareRow[];
  rowCount: number;
  rowsTruncated: boolean;
}

export interface QualityRuleStats {
  id: string;
  label: string;
  attribute: string;
  type: RuleType | 'form';
  severity: Severity;
  violations: number;
  /** Index of the source a form rule belongs to. */
  source?: number;
}

export interface QualityIssue {
  ruleId: string;
  source: number;
  dn: string;
  title: string;
  attribute: string;
  values: string[];
  message: string;
  severity: Severity;
}

export interface QualityResult {
  sources: AnalysisSourceStats[];
  summary: { entries: number; entriesWithIssues: number; issues: number; errors: number; warnings: number; cleanShare: number };
  rules: QualityRuleStats[];
  /** Not sent by the API: fetched a page at a time (see FindingsPage). */
  issues?: QualityIssue[];
  issuesTruncated: boolean;
}

/** A page of an analysis result's findings. */
export interface FindingsPage<T> {
  items: T[];
  /** Findings matching the filters. */
  total: number;
  page: number;
  pageSize: number;
  /** Every finding kept with the result (runs keep at most ANALYSIS_MAX_ISSUES). */
  listed: number;
}

export interface FindingsFilters {
  q?: string;
  rule?: string;
  severity?: Severity;
  source?: number;
  status?: CompareRow['status'];
}

export interface AnalysisResult {
  type: AnalysisType;
  ranAt: string;
  durationMs: number;
  compare?: CompareResult;
  quality?: QualityResult;
  warnings?: string[];
}

// ---------------------------------------------------------------------------
// Background jobs
// ---------------------------------------------------------------------------

export type JobStatus = 'queued' | 'running' | 'succeeded' | 'failed' | 'cancelled';

/** A computation running on the server independently of the page that started it. */
export interface Job {
  id: string;
  kind: 'analysis' | 'metrics' | 'import';
  title: string;
  status: JobStatus;
  /** What the job is about, e.g. { type: 'analysis', id: 'an-…' }. */
  target?: { type: string; id?: string };
  /** The page that shows the result. */
  link?: string;
  entries: number;
  expectedEntries?: number;
  /** What it is doing now, e.g. "Reading Staff Directory". */
  phase?: string;
  createdAt: string;
  startedAt?: string;
  finishedAt?: string;
  error?: string;
  /** Its "ready" notification has been shown. */
  seen: boolean;
  /**
   * The directory definitions its result was computed from: the result is shown only while the
   * user can still read all of them (otherwise 403; run it again).
   */
  reads?: string[];
  /**
   * The result was computed with administrator rights (an administrator may chart any attribute):
   * shown only while the user is still one (otherwise 403; run it again).
   */
  asAdmin?: boolean;
}

/** 202 answer of an endpoint whose work continues in the background. */
export interface PendingResponse {
  pending: true;
  job: Job;
}

export const isPending = (x: unknown): x is PendingResponse =>
  !!x && typeof x === 'object' && (x as { pending?: unknown }).pending === true && !!(x as { job?: unknown }).job;

export const jobActive = (j: Pick<Job, 'status'>) => j.status === 'queued' || j.status === 'running';

export interface LatestAnalysisResult {
  result: AnalysisResult;
  ranBy: string;
  /** The analysis settings changed after this run. */
  stale: boolean;
}

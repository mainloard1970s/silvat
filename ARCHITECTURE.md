# NEXUS Architecture

NEXUS uses a modular Clean Architecture. Each Gradle module has a single responsibility,
and dependencies point inward: UI depends on data contracts, data depends on storage and
engines, and everything depends only on `core` modules. No module ever depends on `app`.

## Layers

### 1. `app` — composition root

- `NexusApplication` and `AppContainer` own the process-scoped composition root: one SQLite
  database, one descriptor store, one durable source repository, and one restorer per provider.
- `MainActivity` and the NEXUS theme (colors, typography, shapes). Startup restoration is launched
  from the activity lifecycle scope; the activity does not own a second database or repository.
- The composition root wires feature, data, and storage modules without introducing a DI framework.

### 2. `features:*` — UI

- Jetpack Compose screens: `dashboard`, `explorer`, `settings`.
- Stateless composables plus state holders (ViewModel) exposing `StateFlow`.
- May depend on `core:common`, `core:models`, and repository **contracts**.
- Must not touch `ContentResolver`, files, or databases directly.

### 3. `data:*` — data ownership

- `data:database`: one versioned SQLite database and the source-descriptor and file-index stores.
  The repository does not create a second database or assume a Room schema that does not exist.
- `data:repositories`: repository implementations behind the contracts; coordinates storage
  providers and engines. This is the only layer that orchestrates reads/writes.

### 4. `storage:*` — platform storage access

- `core:storage-api` defines provider-independent contracts over opaque `StorageUri` values and
  suspend streaming `StorageInputStream`/`StorageOutputStream`, never raw filesystem paths.
- `storage:saf`: implemented SAF provider using `ContentResolver` and `DocumentsContract` for
  user-selected document trees and individual documents, including explicit grant lifecycle.
- `storage:media-store`: implemented MediaStore provider for images, video, audio, and supported
  Downloads collections, with API-aware permissions and pending-item writes.
- `storage:saf` and `storage:media-store` each provide a `StorageSourceRestorer` adapter for
  durable source restoration. The adapters depend only on core contracts; neither provider depends
  on `data:*` or on the other provider.
- `storage:*` modules implement `core:storage-api` contracts and depend only on `core` modules.

### 5. `engines:*` — pure processing logic

- `scanner`: indexes accessible files and metadata.
- `hashing`: streaming content signatures (never loads whole files into memory).
- `duplicate`: exact duplicate detection based on verified signatures.
- `compression` / `extraction`: archive handling with streaming APIs.
- `recovery`: journal-based recovery of interrupted operations.
- Engines are pure Kotlin wherever possible and unit-testable without a device.

### 6. `orchestration:scheduler` — background work

- WorkManager for deferrable, chained background work.
- User-initiated long-running operations use the appropriate foreground-service API when
  the work cannot be deferred.
- No `GlobalScope`, no unstructured fire-and-forget coroutines.

## Dependency rules

| Module | May depend on |
| --- | --- |
| `core:*` | nothing outside `core` |
| `storage:*` | `core:*` |
| `engines:*` | `core:common`, `core:models` |
| `data:*` | `core:*`, `storage:*`, `engines:*` |
| `orchestration:scheduler` | `core:*`, `data:repositories`, `engines:*` |
| `features:*` | `core:common`, `core:models`, `data:repositories` (contracts only) |
| `app` | `features:*`, `core:*`, `data:*`, and provider modules at the composition root |

## Storage access policy

- SAF and MediaStore are abstracted behind `core:storage-api`; callers never assume paths.
- User-granted URI permissions are persisted with `ContentResolver.takePersistableUriPermission`
  only when the picker result includes `FLAG_GRANT_PERSISTABLE_URI_PERMISSION`, and only for the
  read/write modes actually granted. Persisted grants are restored from
  `ContentResolver.persistedUriPermissions` and released when a source is explicitly removed.
- `MANAGE_EXTERNAL_STORAGE` is **never** requested by default. Any future use requires an
  explicit product decision and Play Store justification.
- App-private data of other applications is off-limits by design.

## Concurrency and correctness

- Structured concurrency: work is scoped to ViewModel/lifecycle or WorkManager lifecycles.
- All file processing is streaming and cancellation-safe; partial outputs are cleaned up or
  journaled for recovery.
- Storage failures use the typed `StorageException` hierarchy; coroutine cancellation remains a
  `CancellationException` and is never wrapped as an ambiguous storage failure.

## Phase 2A storage contracts

### Identity and metadata

- `FileHandle` contains `sourceId`, opaque `uri`, `providerId`, nullable `documentId` and
  `volumeId`, and `isDirectory`. It contains no Android type and no raw filesystem path.
- `identityKey` scopes identity by provider, source, and volume, preferring `documentId` over the
  URI fallback. Its versioned, length-prefixed encoding prevents delimiter collisions. A URI alone
  is never a global database key; a document ID keeps identity stable when only the URI changes.
  These are version 2 encodings; any future persisted version 1 identity keys/source IDs require
  an explicit migration before database persistence is introduced.
- `FileMetadata` keeps unknown display name, MIME type, size, and timestamps as `null`.
  `isDirectory` and `providerId` are derived from the handle so they cannot disagree with identity.
- `FileCapabilities` distinguishes `SUPPORTED`, `TEMPORARILY_UNAVAILABLE`, `UNSUPPORTED`, and
  `UNKNOWN` for read, write, rename, and delete. `SUPPORTED` does not guarantee permission or I/O
  success.

### Provider contract and capabilities

- `StorageProvider` provides metadata queries, paginated `Flow<DirectoryPage>` listing with opaque
  resume tokens, streaming reads, and accessibility checks.
- Write, create, rename, and delete have default typed `UnsupportedOperation` failures. Providers
  override only operations they support and declare them in `supportedOperations`. `openWrite`
  accepts `WriteMode.REPLACE` (may truncate) or `WriteMode.APPEND`; the legacy no-mode overload
  retains replace semantics.
- `ProviderOperation` describes provider-level support; `FileCapabilities` describes item-level
  support. They are intentionally separate.

### Errors and access

- `StorageException` covers not found, permission denied/revoked, unsupported operation, already
  exists, invalid handle, insufficient space, read/write failure, provider unavailable,
  operation cancelled, and unknown failure. Diagnostic causes are preserved where safe.
- `AccessRequirement` lets providers describe permission, URI reauthorization, or other user
  action without Android types. SAF persistable-permission implementation remains in `storage:saf`.
- Core contracts do not expose `Context`, `ContentResolver`, `Cursor`, or `DocumentFile`.

### Streaming lifecycle

- The caller owns every opened stream and closes it deterministically with the suspending `use`
  helper or an explicit suspending `close`. `read`/`write`/`flush`/`close` are suspending; provider
  implementations must move blocking I/O, including cleanup, off the main thread and propagate
  coroutine cancellation.
- The previous `Closeable`/`close()` contract was replaced because arbitrary provider close and
  flush operations can block. External implementers and callers must migrate to the suspending API;
  the suspending `use` helper preserves the familiar call-site shape and suppresses close failures
  onto a primary block failure.
- SAF close and flush run on IO with `NonCancellable` cleanup, serialize concurrent closes, and
  retain close failures instead of silently ignoring them. Resource acquisition also closes a
  stream or cursor if cancellation wins during opening. Cleanup is attempted even after
  cancellation. `close` is not an atomic-commit guarantee; failed, cancelled, or abandoned writes
  may leave partial content, so callers must re-query metadata. Public APIs never require
  whole-file byte arrays.

### Fake provider testing

- The test sources of `core:storage-api` contain `InMemoryStorageProvider`, an in-memory,
  test-only provider with create, list, metadata, read/write, capability, permission, missing-file,
  unsupported-operation, write-failure, provider-unavailable, and cancellation controls.
- Unit tests verify real behavior: identity stability, unknown metadata, chunked streaming,
  pagination/resume, capability enforcement, typed error mapping, preserved write causes,
  unsupported default operations, and cancellation propagation.

## SAF provider

### Sources and grants

- `SafPermissionManager` creates `ACTION_OPEN_DOCUMENT_TREE` and `ACTION_OPEN_DOCUMENT` picker
  intents. It never uses `ACTION_GET_CONTENT` or requests `MANAGE_EXTERNAL_STORAGE`.
- `SafSourceRegistration` records the stable source ID, selected tree/document URI, source kind,
  actually granted modes, persistence state, and registration/persisted time when available.
- Persistence requires both the picker’s persistable flag and at least one granted mode. Removal
  releases only a persisted grant with its granted modes; restoration reads actual persisted
  permissions rather than trusting a URI string.

### URI mapping and access scope

- `SafUriMapper` uses `DocumentsContract` document/tree ID and URI-builder APIs. A tree URI is
  converted to its root **document** URI and is never treated as an ordinary file. Handles are
  canonicalized to the registered tree/document URI before provider access. Individual document
  grants are restricted to that exact document; tree grants are restricted to the root and
  descendants verified with `DocumentsContract.isChildDocument` on API 29+. On API 26–28, non-root
  tree-child access requires reauthorization rather than using an unsafe fallback.
- Created and renamed documents are re-queried when possible; a provider-reported document type
  that contradicts the requested create operation is rejected.
- SAF source IDs use a versioned, length-prefixed encoding of source kind, authority, and document
  ID. Tree and individual-document sources therefore remain distinct, and document IDs are scoped
  by authority and source.
- If rename returns a new document ID/URI, the returned handle carries the new identity; the old
  handle is not an alias. If an individual-document grant no longer covers the new ID, rename
  fails with reauthorization required for the new URI and the grant is never elevated to a tree
  grant. The provider operation may already have completed in that case; callers must requery and
  reconcile it rather than assume rollback.
- SAF does not reliably expose a volume ID, so SAF handles currently use `volumeId = null`.
  No content URI is converted to a guessed filesystem path.

### Metadata, capabilities, and pagination

- Metadata and child queries use the API 26+ `Bundle` query overload and close cursors
  deterministically. Directory status comes from `DocumentsContract.Document.MIME_TYPE_DIR`;
  unknown values remain unknown. `FLAG_SUPPORTS_WRITE`, `FLAG_SUPPORTS_DELETE`,
  `FLAG_SUPPORTS_RENAME`, and `FLAG_DIR_SUPPORTS_CREATE` drive capability enforcement when present.
- SAF has no universal native offset pagination. Each `listDirectory` flow opens one child cursor
  and reuses it for all emitted pages; a new flow or resume opens a new cursor and skips to the
  authenticated offset. Only emitted rows are converted, and each emitted page is bounded by
  `pageSize`. The provider cursor may still buffer the full result, and every resume re-queries and
  skips that result; this is not a server-side paging guarantee.
- Version 2 resume tokens use HMAC-SHA-256 with an app-private Android Keystore key. They bind the
  source, directory hash, and offset, contain no raw document URI/ID, and are authenticated rather
  than encrypted. The key is lazily created and reused. Key unavailability or invalidation fails
  closed with a typed provider error; after key rotation old tokens are rejected and the caller
  must restart with a null token. Legacy unkeyed checksum tokens and unknown versions are rejected.
- There is no snapshot consistency guarantee or time-based token expiration. Deleted, inserted, or
  renamed entries can shift offsets between pages, causing duplicates or skips; stale offsets yield
  an empty page. File contents are never read during listing. Rows without a usable MIME type
  produce an explicit error rather than an invented directory value.

### Streams and testing limitations

- `WriteMode.REPLACE` maps to SAF mode `w` and may truncate; `APPEND` maps to `wa`. Streams use IO
  dispatchers for reads, writes, flushes, and closes. Close cleanup uses `NonCancellable`, preserves
  cancellation and primary failures, and does not promise atomic commits. Partial destination
  content is possible after failure or cancellation.
- Robolectric tests use a real `DocumentsProvider` test double for URI, cursor, stream, and document
  command behavior. Robolectric does not provide an `AndroidKeyStore`, so Keystore key creation and
  real device/provider behavior remain unverified. No emulator or real third-party document provider
  was available. High-level `DocumentsContract` helpers can collapse some failures to `null`/`false`;
  these are mapped explicitly to typed errors.

## MediaStore provider

### Collections, sources, and identity

- `MediaStoreStorageProvider` supports images, video, audio, and Downloads where the platform
  exposes them. Downloads requires API 29+; it is not exposed on older APIs and is not assumed to
  be readable with granular media permissions on API 33+.
- A source registration binds a collection and, on API 29+, a real MediaStore volume. The provider
  chooses the primary volume or the sole available volume when possible; callers must supply a
  volume ID when multiple non-primary volumes are present. API 26–28 handles use `volumeId = null`.
- Source IDs use a versioned, length-prefixed hash of collection and volume. Numeric MediaStore IDs
  are interpreted only within that source; they are not global identities. Item handles use
  `providerId = media-store`, a canonical collection/item content URI, and no filesystem path.
- Source registrations are process-local. After process recreation, callers must register the
  collection and volume again before resolving persisted handles; Android runtime permission state
  is still checked independently.
- MediaStore collections are flat. Collection roots represent directories; individual media items
  are files. Directory creation is unsupported.

### Permissions and selected access

- API 26–28 reads use `READ_EXTERNAL_STORAGE`; creates and existing-item mutations use
  `WRITE_EXTERNAL_STORAGE` when required.
- API 29 reads use `READ_EXTERNAL_STORAGE`. New app-owned items use the API 29 pending-item workflow;
  existing-item mutation authorization follows the legacy permission model because write/delete
  consent requests require API 30.
- API 30–32 reads use `READ_EXTERNAL_STORAGE`. New app-owned items may be inserted without a runtime
  permission; existing-item writes use `MediaStore.createWriteRequest`, and deletes use
  `MediaStore.createDeleteRequest` when the platform requires consent.
- API 33+ images, video, and audio use their respective `READ_MEDIA_*` permissions. One collection's
  grant never implies another collection's access. API 34 selected visual access is represented as
  `SELECTED_ONLY`; listing can only consume rows exposed by MediaStore for the user's selection and
  must not be interpreted as access to the entire collection. Audio is not included in selected
  visual access. Downloads on API 33+ is reported unsupported rather than requesting broad storage
  access.
- Permission state is rechecked for operations and between pages. Revocation remains distinct from
  an initial denial until a new grant is observed; access narrowing during pagination is rejected,
  while permission expansion is allowed. The provider does not request permissions automatically;
  callers use the explicit state and `AccessRequirement` to request only the permission required for
  the feature.
- `MANAGE_EXTERNAL_STORAGE` is never requested. No permission bypass or automatic deletion fallback
  is implemented.

### Metadata, capabilities, and pagination

- Item metadata maps `_ID`, `DISPLAY_NAME`, `MIME_TYPE`, `SIZE`, `DATE_MODIFIED`, and `DATE_ADDED`.
  Date columns are converted from seconds to epoch milliseconds. Missing, blank, negative, or
  invalid values remain unknown. Pending state is internal and pending rows are excluded from
  public listings. On API 29+, unknown pending state fails closed for reads and mutations rather
  than being treated as published content.
- Read capability is supported after read authorization succeeds. MediaStore does not expose
  reliable per-item write/rename/delete flags, so those capabilities remain `UNKNOWN`; operations
  perform their own authorization instead of inferring support from extensions.
- Listing uses `_ID ASC` and a bounded cursor strategy. One cursor is reused within a collected
  flow; each new resume flow re-queries and positions at an offset. Only emitted rows are converted,
  and page lists are bounded by `pageSize`, but a provider cursor may buffer the full result.
- MediaStore does not offer a universal limit/offset query API. Resume tokens therefore use an
  authenticated offset rather than invented provider-side paging. Tokens use HMAC-SHA-256 with a
  separate app-private Keystore key and bind source and collection/volume identity without exposing
  raw media URIs or numeric IDs. They are authenticated, not encrypted, and have no time expiration.
- There is no snapshot consistency guarantee. Insertions, deletions, renames, or permission changes
  between pages can cause duplicates, skips, or a typed reauthorization failure. Stale offsets yield
  an empty page.

### Streaming, pending writes, and consent

- Reads and writes use streaming `ContentResolver` APIs through the MediaStore backend. Streams use
  suspending close, IO dispatchers, `NonCancellable` cleanup, deterministic cursor/descriptor
  handling, and typed errors. `WriteMode.REPLACE` maps to `w`; `APPEND` maps to `wa`.
- On API 29+, `createFile` inserts an app-owned item with `IS_PENDING=1` and verifies that it remains
  pending before returning a writable handle. Closing a successful write flushes/closes the stream,
  clears `IS_PENDING`, and verifies publication. Failed or cancelled writes and failed create
  verification clean up only items still known to be pending; cleanup failures are preserved as
  suppressed causes. An item that may already have been published is not deleted automatically.
- Existing-item replacement or append requires the applicable mutation authorization. API 30+
  write/delete consent intents are exposed through `requestConsent`; a non-null intent causes a
  typed `PermissionDenied` with `AccessRequirement.CompleteUserAction`, and the caller must approve
  and retry. API 29 and older use the legacy storage-permission model. No atomicity is promised for
  direct existing-item writes.
- Rename updates display metadata and verifies the result. Delete verifies removal where practical.
  Pending items owned by another writer are not readable, renamed, or deleted implicitly.

### SAF versus MediaStore and testing limitations

- SAF remains the provider for user-selected document trees and arbitrary documents. MediaStore is
  for indexed media collections and is not a replacement for SAF or a scanner. The implementations
  are independent and share only core contracts/models.
- MediaStore tests use Robolectric and an in-memory backend with real cursors and streams. They
  simulate API-level behavior, collection separation, pagination, pending publication, cleanup, and
  consent; they do not prove compatibility with real MediaStore providers or device manufacturers.
  Robolectric does not provide `AndroidKeyStore`, and no emulator/real-device verification was
  available.

## Durable storage source registry

### Descriptor and identity

- `StorageSourceDescriptor` is an Android-independent, schema-versioned value containing provider ID,
  source ID, source kind, optional category/volume/display information, registration and last
  successful access-check timestamps, last known access state, enabled state, removal-pending state,
  and descriptor schema version (currently 2).
- `(providerId, sourceId)` is the durable identity key. Kind, category, and volume are validated
  during restoration so a changed identity cannot silently replace another source. Source identity,
  the persisted descriptor, and current authorization are distinct: a stored descriptor or
  `lastAccessState` is never proof that permission is currently granted.
- No `ContentResolver`, cursor, stream, live provider, or transient Android object is persisted.
  SAF selected URIs remain only in Android's persistable-grant store; the new descriptor table does
  not duplicate them.

### Persistence and migrations

- `data:database` owns the single `nexus-storage.db` SQLite database through `NexusDatabase` and
  `SqliteStorageSourceDescriptorStore`. There is no Room schema or second database in this phase.
- Database schema version 2 uses a composite primary key and unique constraint on
  `(provider_id, source_id)`, plus a provider/source lookup index. All database work runs on the IO
  dispatcher; multi-row snapshots and updates use SQLite transactions.
- The explicit 1→2 migration adds `removal_pending`, upgrades descriptor schema metadata to 2, and
  preserves existing rows and the lookup index. Downgrades and unknown upgrade paths fail instead
  of dropping data. An interrupted snapshot rolls back to the previous transaction state.
- Source descriptor writes touch only `storage_sources`; they do not delete indexed file records.

### Provider restoration and lifecycle

- `core:storage-api` defines the repository, descriptor-store, and restorer contracts.
  `data:repositories` coordinates them without importing Android or either provider. Provider-specific
  restoration remains in `SafStorageSourceRestorer` and `MediaStoreStorageSourceRestorer`.
- SAF restoration starts from actual `ContentResolver.persistedUriPermissions` grants, supports
  targeted/idempotent restore, merges duplicate grant records without losing modes, and preserves
  tree versus individual-document identity. Missing grants become `PERMISSION_REVOKED`; current read
  grants and provider accessibility are checked before reporting `ACCESSIBLE`.
- MediaStore restoration re-registers the descriptor's collection and reliably known volume, then
  rechecks current runtime permission state. Missing or renamed volumes become
  `TEMPORARILY_UNAVAILABLE`, not permanent deletion. Disabled and removal-pending sources are not
  registered again.
- Disable unregisters the in-memory provider source without releasing a SAF grant. Re-enable
  restores it only after current authorization succeeds. Explicit removal is the only operation
  that releases a persisted SAF grant.
- Removal first persists `enabled=false` and `removalPending=true`, then performs provider removal,
  then deletes the descriptor. A failure leaves the row pending; restoration skips it and never
  resurrects it. Retrying removal is idempotent, including after process death.
- Enabled sources move among `ACCESSIBLE`, `TEMPORARILY_UNAVAILABLE`, `PERMISSION_DENIED`,
  `PERMISSION_REVOKED`, `REAUTHORIZATION_REQUIRED`, `UNSUPPORTED`, and `UNKNOWN` only after a fresh
  provider check. Disable preserves the descriptor but unregisters its in-memory source; re-enable
  requires current authorization. `removalPending` is a terminal recovery state until the explicit
  remove retry deletes the descriptor.
- Restoration validates descriptor schemas and identities, rejects duplicates, and writes the merged
  snapshot in one transaction. Provider failure leaves the previous database snapshot intact;
  coroutine cancellation is preserved. Last-known access state is informational until refreshed.

## Application integration and startup restoration

- `NexusApplication` creates one `AppContainer` per process. The container owns one `NexusDatabase`,
  one `SqliteStorageSourceDescriptorStore`, one `DurableStorageSourceRepository`, and one SAF and
  MediaStore restorer. The database is process-scoped rather than activity-scoped; tests and explicit
  shutdown callers use the container's suspending `close()`, while normal process teardown releases
  the SQLite helper with the process.
- `MainActivity` launches `StartupSourceRestoration` from `lifecycleScope`. A mutex serializes
  restoration calls within the process, and the repository's identity-checked merge makes repeated
  restoration idempotent across activity or process recreation. The repository opens the durable
  store lazily on the first restore.
- Startup performs only source lifecycle work: read descriptors, restore enabled sources, revalidate
  actual SAF grants and MediaStore permissions/selected access, and check collection/volume
  availability. It does not list directories, scan files, or start indexing. Disabled and
  removal-pending descriptors are preserved without being registered again.
- Temporarily unavailable and permission-revoked descriptors remain persisted. Repeated restoration
  is idempotent and revalidates current state. Database/provider failures propagate to the activity,
  which logs only the exception class; cancellation is rethrown. A later explicit restore can retry.
- Source descriptors contain identity and lifecycle state only. Future file-index records will refer
  to `(providerId, sourceId)` separately; disabling or removing a source descriptor must not delete
  those file records. No file-index records or scanner are implemented in this phase.

## Phase 3A file index foundation

### Domain, identity, and locators

- `core:models` now contains Android-independent file-index records, observations, sessions,
  directory states, coverage values, and schema versions. `core:storage-api` contains the
  transactional `FileIndexRepository` contract and its request/result/error types.
- Internal `recordId` is independent of provider identity and current location. Provider identity
  keys use versioned, length-prefixed provider/source/volume/document fields. Volume is represented
  explicitly, including null. Location-only and unknown identities have no durable provider key and
  are never merged using a name, URI, size, or timestamp.
- `FileLocation.uri` is transient and is never written to SQLite. A provider-document locator persists
  only its provider document ID and derived location key. An opaque locator persists only a
  provider-approved opaque value. An unreconstructible locator persists only its marker and requires
  revalidation; no raw URI or guessed path is stored.
- Provider document IDs and opaque values can reveal provider-specific names or storage structure.
  App-private SQLite is not assumed to be encrypted. Display names and other indexed metadata are
  likewise sensitive app-private data. No custom cryptography or protected locator store is introduced
  in this phase. If a future protected locator cannot be reconstructed or decrypted, it must become
  unreconstructible and require revalidation rather than being replaced with a guessed location.
- Identity and location collisions are retained as open rows in `index_identity_conflicts`; they are
  not silently resolved and are recoverable through `identityConflicts`. Observation IDs are globally
  unique persisted values and immutable within a page commit.

### Sessions and transactional writes

- Only `RUNNING` is active. Starting a session requires no running session for the same provider and
  source and allocates a new monotonically increasing generation. An active start fails instead of
  replacing the existing session. A per-source runtime row and a partial unique index enforce the
  active-session invariant in SQLite; the durable repository also serializes local mutations.
- Allowed transitions are `RUNNING` to `COMPLETED`, `PARTIALLY_COMPLETED`, `CANCELLED`, `FAILED`, or
  `NEEDS_REVALIDATION`. `PARTIALLY_COMPLETED`, `CANCELLED`, `FAILED`, and `NEEDS_REVALIDATION` can
  resume only with compatible persisted resume state; revalidation is mandatory for permission or
  explicit revalidation states. `COMPLETED` requires a new session, and an already running session
  cannot be resumed. Resume preserves session ID, generation, counters, and history.
- Session transitions and each page commit are transactional. Commits carry input and next tokens,
  directory identity, session generation, token version, and all schema versions. A stale generation,
  wrong source/directory, incompatible schema, or mismatched token is rejected rather than skipped.
  Replaying an identical commit is idempotent only after current session, runtime, claim, attempt,
  and access-revision ownership is revalidated; reusing a commit or observation ID with different
  content creates a conflict. Canonical metadata-page serialization version 2 includes identity and
  directory schema versions and observation/location timestamps; raw URIs remain excluded.

### Directory reconciliation guarantees

- Directory registration and page commits are persistence primitives only; there is no scanner or
  traversal loop. `completeDirectory` records enumeration state but does not reconcile files.
- `completeSession` reconciles only when every required work item is complete, scope-proven, and
  backed by a valid terminal page chain with `SNAPSHOT_GUARANTEED` consistency, current access
  evidence, and no unresolved discovery, attempt, or identity conflict. Partial, failed, cancelled,
  permission-limited, offset-unverified, or mutation-risk sessions do not reconcile. Provider
  mutation is represented as `MUTATION_DETECTED`/`NEEDS_REVALIDATION`.
- Phase 3B.1a has no provider/root-membership proof for discovered children. Registration and
  reconciliation therefore fail closed to the exact immutable session root; a sibling or other
  non-root directory cannot become reconcilable by registration alone.
- Reconciliation is set-based and generation-checked. Records observed anywhere in the current
  session are excluded, so a move between directories is not hidden by scan order. Other unseen
  records in fully enumerated directories become `STALE_CANDIDATE`, never `DELETED_CONFIRMED`, and
  no index row is deleted by reconciliation. Conflicts, source-removed, and confirmed-deleted records
  are excluded.
- Offset pagination has no snapshot guarantee. An incomplete listing never proves deletion, and a
  stale candidate is only a revalidation signal. A move into an unvisited area can remain uncertain;
  it is not automatically deleted.

### Schema, coverage, and deferred work

- Database schema version 6 preserves the phase-3 index tables and adds the schema-4 queue,
  attempt, ownership, root, and access-snapshot tables plus schema-4/5/6 integrity triggers. Fresh
  databases and 1→2→3→4→5→6 migrations are supported. Migration failure rolls back without deleting
  source descriptors or unrelated records. Legacy RUNNING sessions are recovered without fabricating
  fencing tokens or completion evidence. Existing reconciliation proofs and conflict acknowledgments
  are preserved as `LEGACY_UNVERIFIED`; existing work is not silently made reconciliation-eligible.
  Schema-6 creation records whether a session is deliberately unscoped, has an immutable committed
  root, or has unverifiable legacy scope. Root, ownership, claim, access, proof, and acknowledgment
  transitions are guarded in SQLite as well as in repository transactions. There are no foreign-key
  cascades and no fingerprint table.
- Terminal reconciliation requires a canonical-v2, single-session-fence page chain with exact
  directory/work/attempt/commit identity, sequential coordinates, a null initial token, and non-null
  linked subsequent tokens. Completed-session replay validates the proof's original fence and current
  replay ownership; it does not trust a legacy completion marker.
- Coverage is scoped to the latest session and its immutable requested root. Enumeration counts
  require `COMPLETE_FLOW` and `SNAPSHOT_GUARANTEED`; historical files and other sessions do not inflate
  current counts. Unscoped or unverifiable sessions fail closed, and persisted access state is never
  represented as live Android authorization.
- Busy acquisition and transaction-body failures are retried with a fresh bounded transaction. An
  ambiguous commit-time failure is propagated rather than retried or reported as successful; Android
  SQLite cannot safely determine whether that commit completed.
- Access snapshots are immutable, sequential revisions with a compare-and-swap current pointer.
  Provider-backed authorization inspection belongs to the provider integration layer and occurs
  outside the SQLite write transaction. Android permission state can change after that inspection
  and before the database commit; SQLite fencing cannot provide atomic proof of live Android
  authorization. This time-of-check/time-of-use boundary is explicit, and requested root/scope is
  immutable and cannot be expanded by an access refresh.
- Coverage access scope is provider-neutral: `FULL`, `SELECTED`, `SINGLE_DOCUMENT`, `TREE_SUBTREE`,
  or `UNKNOWN`. It is supplied with the session, defaults to `UNKNOWN`, and is never inferred from
  returned files. Selected and limited scopes remain partial even when their known directories are
  fully enumerated. `scopedEnumerationComplete` describes only known directories in the requested
  scope; it never means the entire device was indexed.
- `engines:scanner` remains unimplemented. Traversal, content reads, hashing, fingerprinting,
  duplicate detection, compression, automatic file operations, and startup indexing are deferred.
  Provider access-scope inspection and shared provider composition remain scanner integration work.

## Dependency injection

Constructor injection is the required pattern. `AppContainer` is the app composition root and
wires the existing database, repository, and provider restorers explicitly. Hilt has not been added;
no service locator or additional global singleton is used.

# NEXUS Architecture

NEXUS uses a modular Clean Architecture. Each Gradle module has a single responsibility,
and dependencies point inward: UI depends on data contracts, data depends on storage and
engines, and everything depends only on `core` modules. No module ever depends on `app`.

## Layers

### 1. `app` — composition root

- `MainActivity` and the NEXUS theme (colors, typography, shapes).
- Wires feature modules together and will host the DI setup.
- Contains no business logic and no storage code.

### 2. `features:*` — UI

- Jetpack Compose screens: `dashboard`, `explorer`, `settings`.
- Stateless composables plus state holders (ViewModel) exposing `StateFlow`.
- May depend on `core:common`, `core:models`, and repository **contracts**.
- Must not touch `ContentResolver`, files, or databases directly.

### 3. `data:*` — data ownership

- `data:database`: Room database, DAOs, entities, and the operation journal used for recovery.
- `data:repositories`: repository implementations behind the contracts; coordinates storage
  providers and engines. This is the only layer that orchestrates reads/writes.

### 4. `storage:*` — platform storage access

- `core:storage-api` defines provider-independent contracts over opaque `StorageUri` values and
  suspend streaming `StorageInputStream`/`StorageOutputStream`, never raw filesystem paths.
- `storage:saf`: implemented SAF provider using `ContentResolver` and `DocumentsContract` for
  user-selected document trees and individual documents, including explicit grant lifecycle.
- `storage:media-store`: MediaStore implementation for media collections.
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
| `app` | `features:*`, `core:*` |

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
  descendants verified with `DocumentsContract.isChildDocument`.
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

## Dependency injection

Constructor injection is the required pattern. Hilt is the chosen DI library and will be
introduced with the first injectable component (expected: `data:database`). It was deliberately
left out of the phase 1 foundation to keep the initial build minimal; no service locator or
global singletons will be used as a substitute.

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
- `storage:saf`: Storage Access Framework implementation for user-selected documents/trees,
  including persistable URI permission handling where supported.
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
  when the provider supports it (`FLAG_GRANT_PERSISTABLE_URI_PERMISSION`).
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
  URI fallback. A URI alone is never a global database key.
- `FileMetadata` keeps unknown display name, MIME type, size, and timestamps as `null`.
  `isDirectory` and `providerId` are derived from the handle so they cannot disagree with identity.
- `FileCapabilities` distinguishes `SUPPORTED`, `TEMPORARILY_UNAVAILABLE`, `UNSUPPORTED`, and
  `UNKNOWN` for read, write, rename, and delete. `SUPPORTED` does not guarantee permission or I/O
  success.

### Provider contract and capabilities

- `StorageProvider` provides metadata queries, paginated `Flow<DirectoryPage>` listing with opaque
  resume tokens, streaming reads, and accessibility checks.
- Write, create, rename, and delete have default typed `UnsupportedOperation` failures. Providers
  override only operations they support and declare them in `supportedOperations`.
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

- The caller owns every opened stream and closes it deterministically, normally with `use`.
  `read`/`write`/`flush` are suspending; provider implementations must move blocking I/O off the
  main thread and propagate coroutine cancellation.
- `close` flushes and releases resources but is not an atomic-commit guarantee. Failed, cancelled,
  or abandoned writes may leave partial content; callers must re-query metadata rather than assume
  rollback. Public APIs never require whole-file byte arrays.

### Fake provider testing

- The test sources of `core:storage-api` contain `InMemoryStorageProvider`, an in-memory,
  test-only provider with create, list, metadata, read/write, capability, permission, missing-file,
  unsupported-operation, write-failure, provider-unavailable, and cancellation controls.
- Unit tests verify real behavior: identity stability, unknown metadata, chunked streaming,
  pagination/resume, capability enforcement, typed error mapping, preserved write causes,
  unsupported default operations, and cancellation propagation.

## Dependency injection

Constructor injection is the required pattern. Hilt is the chosen DI library and will be
introduced with the first injectable component (expected: `data:database`). It was deliberately
left out of the phase 1 foundation to keep the initial build minimal; no service locator or
global singletons will be used as a substitute.

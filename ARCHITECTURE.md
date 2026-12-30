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

- `core:storage-api` defines the storage contracts. All APIs use content URIs and
  provider-compatible streams (`InputStream`/`OutputStream`), never assumed filesystem paths.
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
- Errors are explicit (sealed result types), never silent defaults.

## Dependency injection

Constructor injection is the required pattern. Hilt is the chosen DI library and will be
introduced with the first injectable component (expected: `data:database`). It was deliberately
left out of the phase 1 foundation to keep the initial build minimal; no service locator or
global singletons will be used as a substitute.

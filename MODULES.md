# NEXUS Modules

All modules apply the shared configuration in `gradle/shared/android-config.gradle`
(compileSdk 37.2, minSdk 26, Java 17, Build-Tools 37.0.0). Each module declares only its
`namespace` and its own dependencies. Versions are centralized in `gradle/libs.versions.toml`.

| Module | Namespace | Responsibility | Status |
| --- | --- | --- | --- |
| `app` | `com.nexus.app` | Application composition root, startup restoration, entry point, and theme | Implemented (placeholder UI) |
| `core:common` | `com.nexus.core.common` | Shared pure-Kotlin utilities | Empty skeleton |
| `core:models` | `com.nexus.core.models` | File identity, metadata, capabilities, durable source descriptors, and file-index domain models | Implemented (pure Kotlin + unit tests) |
| `core:security` | `com.nexus.core.security` | Security/crypto helpers | Empty skeleton |
| `core:permissions` | `com.nexus.core.permissions` | Permission contracts and helpers | Empty skeleton |
| `core:storage-api` | `com.nexus.core.storageapi` | Provider contracts, suspending streams, errors, source and file-index repository contracts, and fake provider tests | Implemented (contracts + unit tests) |
| `data:database` | `com.nexus.data.database` | Single versioned SQLite source/file-index stores and schema 3 migrations | Implemented |
| `data:repositories` | `com.nexus.data.repositories` | Durable source lifecycle, provider restoration, and file-index repositories | Implemented |
| `storage:saf` | `com.nexus.storage.saf` | SAF provider, grant lifecycle, authenticated resume tokens, and Robolectric tests | Implemented |
| `storage:media-store` | `com.nexus.storage.mediastore` | MediaStore collections, permissions, streaming, pending writes, and tests | Implemented |
| `engines:scanner` | `com.nexus.engines.scanner` | File indexing and metadata scan | Empty skeleton |
| `engines:hashing` | `com.nexus.engines.hashing` | Streaming content signatures | Empty skeleton |
| `engines:duplicate` | `com.nexus.engines.duplicate` | Exact duplicate detection | Empty skeleton |
| `engines:compression` | `com.nexus.engines.compression` | Archive compression | Empty skeleton |
| `engines:extraction` | `com.nexus.engines.extraction` | Archive extraction | Empty skeleton |
| `engines:recovery` | `com.nexus.engines.recovery` | Interrupted-operation recovery | Empty skeleton |
| `orchestration:scheduler` | `com.nexus.orchestration.scheduler` | WorkManager scheduling | Empty skeleton |
| `features:dashboard` | `com.nexus.features.dashboard` | Dashboard UI | Implemented (empty state) |
| `features:explorer` | `com.nexus.features.explorer` | File explorer UI | Empty skeleton |
| `features:settings` | `com.nexus.features.settings` | Settings UI | Empty skeleton |

## Current Gradle dependencies

- `app` → `features:dashboard`, `core:models`, `core:storage-api`, `data:database`,
  `data:repositories`, `storage:saf`, `storage:media-store`, and `kotlinx-coroutines-core` at the
  composition root
- `core:storage-api` → `core:models` and `kotlinx-coroutines-core`
- `storage:saf` → `core:models`, `core:storage-api`, and `kotlinx-coroutines-core`
- `storage:media-store` → `core:models`, `core:storage-api`, and `kotlinx-coroutines-core`; it has
  no dependency on `storage:saf`
- `data:database` → `core:models`, `core:storage-api`, and `kotlinx-coroutines-core`
- `data:repositories` → `core:models`, `core:storage-api`, `data:database`, and
  `kotlinx-coroutines-core`; provider restorers are injected through core contracts
- JUnit is test-only in `app`, `core:models`, `core:storage-api`, `data:database`,
  `data:repositories`, `storage:saf`, and `storage:media-store`; Robolectric is test-only in the app,
  database, repository, and storage provider modules for Android API and provider test doubles
- Compose/AndroidX dependencies remain in `app` and `features:dashboard`

Remaining modules intentionally have no inter-module dependencies yet. Dependencies are added
with implementation work, following the rules in [ARCHITECTURE.md](ARCHITECTURE.md).

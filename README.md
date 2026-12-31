# NEXUS

Intelligent Storage & Data Management Engine for Android.

NEXUS is a privacy-first storage management application. It is **not** a basic file manager
and **not** a RAM cleaner. Its goals are to index user-accessible files, analyze metadata and
content signatures, detect exact duplicates safely, compress and extract archives, organize
files intelligently, estimate storage savings, and recover safely from interrupted operations.

NEXUS cannot and does not attempt to:

- Access private app-private data belonging to other applications.
- Clear all system caches or "accelerate" CPU/RAM.
- Bypass Android storage permissions.

## Platform

- Language: Kotlin (AGP built-in Kotlin support)
- UI: Jetpack Compose, Material 3, dark-first theme
- Architecture: modular Clean Architecture (see [ARCHITECTURE.md](ARCHITECTURE.md))
- Database: Room / SQLite (planned, `data:database`)
- Async: Kotlin Coroutines and Flow; WorkManager for deferrable background work
- Minimum SDK: 26 (Android 8.0)
- Compile/Target SDK: 37.2 / 37

## Modules

NEXUS is split into Gradle modules. See [MODULES.md](MODULES.md) for the full table and
[DEVELOPMENT_ROADMAP.md](DEVELOPMENT_ROADMAP.md) for the implementation plan.

| Group | Modules |
| --- | --- |
| App | `app` |
| Core | `core:common`, `core:models`, `core:security`, `core:permissions`, `core:storage-api` |
| Data | `data:database`, `data:repositories` |
| Storage | `storage:saf`, `storage:media-store` |
| Engines | `engines:scanner`, `engines:hashing`, `engines:duplicate`, `engines:compression`, `engines:extraction`, `engines:recovery` |
| Orchestration | `orchestration:scheduler` |
| Features | `features:dashboard`, `features:explorer`, `features:settings` |

## Current status

Phase 1 (foundation) is complete:

- Gradle project with version catalog and centralized shared Android configuration.
- All 20 modules created with enforced dependency boundaries.
- `app` module with `MainActivity`, NEXUS dark theme (colors, typography, shapes).
- `features:dashboard` with an initial empty-state dashboard placeholder.
- Full debug build verified: `./gradlew assembleDebug` → `BUILD SUCCESSFUL`.

No storage operations are implemented yet. The dashboard placeholder performs no scanning,
hashing, or file access.

## Building

Requirements:

- JDK 17
- Android SDK Platform 37.2 and Build-Tools 37.0.0 (install via Android Studio SDK Manager)

```bash
./gradlew assembleDebug      # builds the app and every library module
./gradlew :app:assembleDebug # builds only the app APK
```

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.

## Documentation

- [ARCHITECTURE.md](ARCHITECTURE.md) — layers, dependency rules, storage access design
- [MODULES.md](MODULES.md) — module responsibilities and allowed dependencies
- [DEVELOPMENT_ROADMAP.md](DEVELOPMENT_ROADMAP.md) — phased implementation plan
- [ENGINEERING_RULES.md](ENGINEERING_RULES.md) — binding engineering rules

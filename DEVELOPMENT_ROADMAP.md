# NEXUS Development Roadmap

## Phase 1 — Foundation (completed)

- [x] Inspect existing repository and environment (repo contained only a placeholder README)
- [x] Gradle project, version catalog, centralized shared Android config
- [x] All 20 modules with namespaces and dependency boundaries
- [x] `app` module: manifest, `MainActivity`, NEXUS dark theme
- [x] `features:dashboard` empty-state placeholder
- [x] Documentation set
- [x] Verified: `./gradlew assembleDebug` → BUILD SUCCESSFUL (443 tasks, all modules)

## Phase 2 — Storage access contracts (next)

- [ ] Define `core:storage-api` contracts: URI-based file handles, streaming read/write,
      metadata model, persistable permission handling
- [ ] Implement `storage:saf` and `storage:media-store` providers
- [ ] Unit tests for contract behavior with fake providers

## Phase 3 — Scanning and duplicates

- [x] Phase 3A file-index foundation in core/data modules; `engines:scanner` remains unimplemented
- [ ] `engines:scanner`: incremental indexing of user-accessible files
- [ ] `engines:hashing`: streaming signatures
- [ ] `engines:duplicate`: exact duplicate detection with verification before any deletion
- [x] SQLite file-index schema and migrations in `data:database` (schema 3; no Room)

## Phase 4 — Archives

- [ ] `engines:compression` and `engines:extraction` with streaming, cancellation-safe APIs

## Phase 5 — Recovery and scheduling

- [ ] Operation journal and `engines:recovery`
- [ ] `orchestration:scheduler` with WorkManager; foreground-service policy for long-running tasks

## Phase 6 — Features

- [ ] Real dashboard data, `features:explorer`, `features:settings`
- [ ] Hilt DI introduction

## Phase 7 — Hardening and release

- [ ] Unit and instrumentation test suites, lint clean, benchmark critical engines
- [ ] Privacy review, Play Store compliance review, signed release

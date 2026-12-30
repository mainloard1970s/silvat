# NEXUS Engineering Rules

These rules are binding for all NEXUS contributions.

## Language and tooling

- Kotlin first; Java only where strictly required.
- Versions live in `gradle/libs.versions.toml`; no hardcoded versions in module scripts.
- Shared Android config lives in `gradle/shared/android-config.gradle`; modules declare only
  namespace and dependencies.
- AGP built-in Kotlin is used: do **not** apply `org.jetbrains.kotlin.android`.
- No deprecated libraries unless absolutely necessary and documented.

## Architecture

- Respect the module dependency rules in [ARCHITECTURE.md](ARCHITECTURE.md).
- Strict separation of UI, domain, and data. UI never accesses storage or databases directly.
- Repository pattern for data access; constructor injection everywhere.
- No `GlobalScope`, no singletons holding state, no service locator.
- No blocking I/O on the main thread; state is exposed via `StateFlow`/`Flow`.

## File processing

- Stream all file content; never load entire large files into memory.
- Operations must be cancellation-safe and explicitly handle errors.
- Never delete or modify a file based on a single unchecked signal; duplicate detection
  requires verified exact signatures.
- Interrupted operations must be recoverable through the operation journal.

## Storage and privacy

- Use content URIs and provider streams; never assume filesystem paths.
- Persist user-granted URI permissions where supported.
- Do not request `MANAGE_EXTERNAL_STORAGE` by default.
- Never access other apps' private data; never claim cache clearing or RAM/CPU acceleration.

## Quality gates

- `./gradlew assembleDebug` must pass before any change is delivered.
- New business logic must have unit tests; Android-dependent code gets instrumentation tests.
- Do not claim a successful build without actual build output.
- Do not commit build outputs, `local.properties`, or secrets.

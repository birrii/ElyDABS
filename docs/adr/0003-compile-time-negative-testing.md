# ADR-0003: Compile-Time Negative Testing Strategy

- **Status:** Accepted
- **Date:** 2026-11-27

## Context

Phase 1 requires automated negative tests proving that invalid DSL usages (wrong column value type, `null` assigned to non-null column, `eq null`, wrong `set` type, incompatible comparison types) fail to compile under Kotlin 2.4.21.

Two options were evaluated:
1. **`dev.zacsweers.kctfork:core:0.14.0`** (`testImplementation` only) — actively maintained fork of `kotlin-compile-testing` supporting Kotlin 2.4.x on Maven Central.
2. **Dedicated Gradle negative source set** invoking a failing `compileKotlin` task via Gradle TestKit or a custom task.

## Decision

Use `dev.zacsweers.kctfork:core:0.14.0` as a `testImplementation` dependency (pinned in `gradle/libs.versions.toml`) to compile minimal Kotlin snippets in-process inside JUnit 5 tests and assert both `COMPILATION_ERROR` and the compiler diagnostic message.

## Consequences

- Fast (~1–2s), self-contained JUnit 5 tests that run automatically in `./gradlew clean check` without custom Gradle task orchestration.
- Adds one test-only dependency (`kctfork:core`); runtime/published classpath remains untouched.
- If a future Kotlin upgrade outpaces `kctfork`, we can swap the test helper to invoke `kotlinc` directly without changing any test cases.

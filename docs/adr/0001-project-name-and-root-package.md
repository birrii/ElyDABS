# ADR-0001: Project Name and Root Package

- **Status:** Accepted
- **Date:** 2026-11-27

## Context

`DATABASE_DESIGN.md` left the project name as an open question, and the repository had no existing Kotlin source tree or Maven group convention.

## Decision

1. Use `ElyDABS` as `rootProject.name`.
2. Use `elydabs` (lowercase) as the Gradle `group` and root Kotlin package, with subpackages matching Section 16 of `DATABASE_DESIGN.md`:
   - `elydabs.schema`
   - `elydabs.query`
   - `elydabs.runtime`
   - `elydabs.jdbc`
   - `elydabs.sqlite`

## Consequences

- Short, consistent imports without a domain-name prefix while the library is personal-first and distributed via composite build or `mavenLocal`.
- If published to Maven Central later, the group coordinate will need a verified domain namespace.

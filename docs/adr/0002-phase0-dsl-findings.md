# ADR-0002: Phase 0 DSL and Type Inference Findings

- **Status:** Accepted
- **Date:** 2026-11-27

## Context

Phase 0 implemented a minimal spike of `Table`, `Column<T>`, `SqlType<T>`, predicate AST, `SqliteDialect`, and single-connection SQLite execution to validate DSL ergonomics, type inference, and `nullable()` under Kotlin 2.4.21 and Java 21.

## Decisions & Empirical Findings

1. **`nullable()` and `primaryKey()` as `Table` member extensions:** Top-level extensions in `elydabs.schema` forced callers in other packages to import them explicitly alongside `Table`. Moving them to `protected` member extensions on `Table` makes `object Players : Table("players")` self-contained with a single import.
2. **Nullable column predicates via `@JvmName` overloads:** Because `Column<T>` is invariant in `T`, `Column<T>` (`T : Any`) and `Column<T?>` (`T : Any`) are disjoint. Providing `@JvmName("...Nullable")` overloads allows `Players.lastSeen gte now` to infer cleanly while still rejecting `Players.lastSeen eq null` at compile time (enforcing `isNull()` / `isNotNull()`).
3. **Anonymous `Table` subclass quirk in Kotlin 2.4.21:** Named `object Homes : Table("homes")` infers `override val primaryKey = compositeKey(owner, name)` with no explicit type. Local anonymous `object : Table(...)` referencing delegated `by` properties inside an untyped `override val primaryKey` triggers `TYPECHECKER_HAS_RUN_INTO_RECURSIVE_PROBLEM`; adding `: PrimaryKey` resolves it. Production schemas use named `object` declarations, so no API change is needed.
4. **Pure `SqlType<T>` without JDBC imports:** Encoding/decoding via `toRaw`/`fromRaw` keeps `elydabs.schema`, `elydabs.query`, and `elydabs.sqlite` completely free of `java.sql.*`.

## Consequences

- The core DSL from `DATABASE_DESIGN.md` compiles and executes cleanly against real SQLite with no breaking changes to the target API.
- Phase 1 can proceed on top of this schema/AST/dialect foundation without redesigning the DSL.

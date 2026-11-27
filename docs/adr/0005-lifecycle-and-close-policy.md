# ADR-0005: Database Lifecycle State Machine and Close Policy

- **Status:** Accepted
- **Date:** 2026-11-27

## Context

`DATABASE_DESIGN.md` Section 6.1 specifies the lifecycle state machine (`NEW -> OPENING -> OPEN -> CLOSING -> CLOSED`), idempotent `close()`, no reopening of closed databases, and requires choosing an explicit policy for in-flight operations when `close()` is called.

## Decision

1. **States:** `NEW`, `OPENING`, `OPEN`, `CLOSING`, `CLOSED`.
   - `open()` is only valid from `NEW`. Calling `open()` from `OPEN`, `OPENING`, `CLOSING`, or `CLOSED` fails fast (`IllegalStateException` for already-opening/open; `DatabaseClosedException` for closing/closed).
   - If `open()` fails, any partially opened connections are closed immediately and the database transitions to `CLOSED` (not reusable), propagating `ConnectionFailureException`.
2. **Close policy — reject new, drain in-flight up to `closeTimeout`, then close connections:**
   - `close()` atomically transitions `OPEN -> CLOSING` (or `NEW -> CLOSED`). New operations immediately fail with `DatabaseClosedException` before acquiring any lane.
   - `close()` suspends (outside user cancellation via bounded `NonCancellable` cleanup) until all in-flight operations finish and release their lane permits, up to `execution.closeTimeout` (default `5.seconds`).
   - Once drained (or on drain timeout), all JDBC connections are closed safely and state transitions to `CLOSED`.
   - Concurrent or repeated `close()` calls are idempotent and await the same close completion.

## Consequences

- In-flight writes are not abruptly severed mid-statement during graceful shutdown (Bukkit `onDisable`, Ktor `ApplicationStopping`, Kord shutdown).
- Shutdown cannot hang indefinitely if a slow query ignores cancellation, because `closeTimeout` bounds the drain wait.

# ADR-0009: Implicit `CoroutineContext` Transaction Propagation

- **Status:** Accepted
- **Date:** 2026-11-27

## Context

Inside `db.transaction { ... }` and `db.readTransaction { ... }`, `BoundTable` operations and `db.query`/`db.execute` must execute on the transaction's pinned connection rather than acquiring a new lane permit (which would deadlock on the writer `Mutex` or break snapshot isolation).

Two API styles were considered:
1. **Implicit `CoroutineContext` propagation** (`db.transaction { players.update { ... } }`), matching `DATABASE_DESIGN.md` Section 11.
2. **Explicit transaction receiver** (`db.transaction { tx -> tx.table(Players).update { ... } }`).

## Decision

Use **implicit `CoroutineContext` propagation** via `TransactionContext(Map<Database, ActiveTransaction>)` (never `ThreadLocal`, since coroutines may resume across threads).

- Keying by `Database` identity rejects nested transactions on the **same** database immediately (`TransactionFailureException`) without deadlocking, while allowing an inner transaction on a **different** `Database` (explicitly non-atomic across databases).
- An `AtomicBoolean` exclusivity guard on `ActiveTransaction` rejects concurrent child coroutines attempting to share the same transaction connection (`TransactionFailureException`).
- `ActiveTransaction` tracks `isReadOnly`; write operations inside `db.readTransaction` are rejected immediately with `TransactionFailureException`.

## Consequences

- Call-site code matches `DATABASE_DESIGN.md` Section 11 directly: helpers and domain functions taking `BoundTable` participate in an enclosing transaction without plumbing a `tx` parameter through every signature.
- Concurrent misuse from `launch`/`async` children fails loudly at runtime rather than corrupting JDBC connection state.

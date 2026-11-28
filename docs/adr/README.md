# Architecture Decision Records (ADR)

Verified index of all ElyDABS Architecture Decision Records (`ADR-0001` through `ADR-0016`).

| ID | Title | Status |
|---|---|---|
| [ADR-0001](0001-project-name-and-root-package.md) | Project Name and Root Package | Accepted |
| [ADR-0002](0002-phase0-dsl-findings.md) | Phase 0 DSL and Type Inference Findings | Accepted |
| [ADR-0003](0003-compile-time-negative-testing.md) | Compile-Time Negative Testing Strategy | Accepted |
| [ADR-0004](0004-bigdecimal-fixed-scale-integer.md) | Fixed-Scale Integer Storage for `bigDecimal(scale)` | Accepted |
| [ADR-0005](0005-lifecycle-and-close-policy.md) | Database Lifecycle State Machine and Close Policy | Accepted |
| [ADR-0006](0006-statement-cancel-sqlite-jdbc.md) | `Statement.cancel()` Behavior with `sqlite-jdbc` | Accepted |
| [ADR-0007](0007-begin-immediate-sqlite-jdbc.md) | `BEGIN IMMEDIATE` Strategy for Phase 3 Transactions | Proposed (verified experimentally for Phase 3) |
| [ADR-0008](0008-readonly-readers-and-query-enforcement.md) | Read-Only Enforcement on Reader Connections and `db.query` | Accepted |
| [ADR-0009](0009-coroutine-context-transactions.md) | Implicit `CoroutineContext` Transaction Propagation | Accepted |
| [ADR-0010](0010-single-connection-query-only-enforcement.md) | Single-Connection and Writable-Transaction `PRAGMA query_only` Enforcement | Accepted |
| [ADR-0011](0011-paper-packaging-shadow-and-sqlite-driver.md) | Paper Packaging, Shadow Relocation, and `sqlite-jdbc` Driver Strategy | Accepted |
| [ADR-0012](0012-sqlite-migrations-and-foreign-key-rebuild.md) | SQLite `user_version` Migrations and Table-Rebuild `PRAGMA foreign_keys` Protocol | Accepted |
| [ADR-0013](0013-transaction-interrupt-poisoning.md) | SQLite Interrupt Auto-Rollback and Poisoned Transaction State | Accepted |
| [ADR-0014](0014-cleanup-error-handling-and-connection-healing.md) | Cleanup Error Handling and Dirty Connection Replacement | Accepted |
| [ADR-0015](0015-raw-sql-execution-and-query-guards.md) | Raw SQL Execution and Query Guards (`ReadOnlySqlGuard` / `ExecutionSqlGuard`) | Accepted |
| [ADR-0016](0016-flow-collection-reentrancy-guard.md) | `CoroutineContext`-Scoped Flow Collection Re-entrancy Guard (H5) | Accepted |

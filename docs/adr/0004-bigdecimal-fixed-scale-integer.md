# ADR-0004: Fixed-Scale Integer Storage for `bigDecimal(scale)`

- **Status:** Accepted
- **Date:** 2026-11-27

## Context

In Phase 1, `BigDecimalSqlType` stored values as SQLite `TEXT` (`toPlainString()`). That preserves exact decimal digits without IEEE-754 rounding, but SQLite compares `TEXT` lexicographically — so `WHERE amount > ?` and `ORDER BY amount DESC` produce wrong numeric ordering (e.g., `"9.00" > "10.00"` and `"-2.00" > "-1.00"`).

Two options were considered:
1. Store `BigDecimal` as scaled 64-bit `INTEGER` (`bigDecimal(scale = n)`), storing `value.movePointRight(scale).longValueExact()` (with explicit `ArithmeticException` on scale overflow or `Long` overflow).
2. Keep `TEXT` storage and reject comparisons/`ORDER BY` on `BigDecimal` columns at query-build time.

## Decision

Adopt **fixed-scale `INTEGER` storage**: `bigDecimal(scale: Int = 2, name: String? = null)` backed by `BigDecimalSqlType(scale: Int)`.

- Encoding shifts right by `scale` and calls `longValueExact()` — rejecting fractional precision beyond `scale` and `Long` overflow loudly instead of silently rounding or truncating.
- Decoding calls `BigDecimal.valueOf(unscaledLong, scale)` — preserving exact scale.
- SQLite `INTEGER` gives exact numeric `<`, `<=`, `>`, `>=`, `=`, and `ORDER BY` semantics.
- For raw SQL parameters (where no column `scale` exists), `BigDecimal` parameters are rejected with `UnsupportedParameterTypeException` to avoid silent scale mismatch; callers pass the explicit scaled `Long` or `String` matching their raw SQL query.

## Consequences

- Numeric comparisons and `ORDER BY` on `BigDecimal` columns are exact and index-friendly in SQLite.
- Maximum magnitude is bounded by signed 64-bit `Long` divided by `10^scale` (e.g., `±9.22 × 10^16` at `scale = 2`), which covers all game economy and financial balances.
- Values with more decimal places than `scale` fail fast on bind rather than rounding silently.

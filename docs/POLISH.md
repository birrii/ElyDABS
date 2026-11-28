# Báo cáo Hoàn thiện (Polish P1–P6) — ElyDABS

- **Base trước polish:** `ea40958` (`main`)
- **HEAD cuối polish:** cập nhật tại commit này (`docs/POLISH.md`)
- **Trạng thái kiểm chứng cuối (`main` @ `534978b`):**
  - Root (`.\gradlew.bat clean check --console=plain`): **24 suites, 132/132 PASS** (`0` fail, `0` err, `0` skip, `26s`)
  - `examples/ktor` (`.\gradlew.bat -p examples\ktor clean check --console=plain`): **1 suite, 6/6 PASS** (`12s`)
  - `examples/bukkit` (`.\gradlew.bat -p examples\bukkit clean check --console=plain`): **1 suite, 5/5 PASS** + `verifyShadowJar` (`4,364,011` bytes, `2,253` entries, `9s`) *(chưa smoke test trên server Paper thật)*
  - `examples/kord` (`.\gradlew.bat -p examples\kord clean check --console=plain`): **1 suite, 3/3 PASS** (`5s`) *(không kết nối Discord Gateway thật)*
  - **Tổng chuẩn:** **27 suites, 146/146 PASS**
  - **50x Stress (`.\gradlew.bat stressTest --console=plain`):** **50/50 vòng, 3,050/3,050 PASS** (`0` fail, `bgWrites=32334`, `wall=74.40s`, `cpuSum=294.91s`)

---

## P1. Cleanup sau commit (`2235cca`, cập nhật `ADR-0014`)
- **Thay đổi:** Khi SQLite `commit()` đã thành công (`committed = true`) trong `db.transaction` hoặc một step của `db.migrate` mà cleanup sau commit (`c.autoCommit = true` hoặc `PRAGMA foreign_keys = ON`) lỗi:
  - `primaryFailure == null`: **không ném lỗi ra caller**; trả kết quả đã commit bình thường, thay connection bẩn ngầm qua `replaceDirtyConnection` (nếu mở lại connection thất bại nghiêm trọng thì đóng `Database` sang `CLOSED` mà vẫn không che giấu kết quả đã commit), đồng thời ghi JUL `WARNING` (`SEVERE` nếu reopen lỗi) và gắn `cleanupWarning` vào `DatabaseEvent` (sau P5).
  - `primaryFailure is CancellationException` (kịch bản H6 cancel quanh commit): giữ nguyên `CancellationException` lan truyền, vẫn thay connection bẩn ngầm và gắn `addSuppressed` + ghi cảnh báo.
- **Kiểm chứng:** `CleanupErrorsH4Test` (`10/10` PASS gồm test giả lập lỗi `autoCommit = true` sau commit ở `transaction`, lỗi `PRAGMA foreign_keys = ON` sau commit ở `migrate`, và H6 cancel quanh commit), cập nhật [docs/adr/0014-cleanup-error-handling-and-connection-healing.md](adr/0014-cleanup-error-handling-and-connection-healing.md) và `DATABASE_DESIGN.md` §11.

## P2. `migrate` timeout (`e7e90f2`)
- **Làm rõ semantics:** Timeout trong `db.migrate` áp dụng **theo từng version step** (mỗi `version(n)` chạy trong một write transaction riêng qua `runTransactionBody(tx, timeout)`), tránh migration catch-up nhiều bước bị hụt budget lẫn nhau.
- **Cấu hình mới:**
  - `ExecutionConfig.migrationTimeout: Duration = 5.minutes` (`Duration.ZERO` để tắt, tách khỏi mặc định `30.seconds` của `transactionTimeout`).
  - `Database.migrate(migrations: Migrations, timeout: Duration = config.execution.migrationTimeout): MigrationReport` cho phép override theo từng lượt gọi mà giữ tương thích caller 1 tham số.
- **Kiểm chứng:** `MigrationTest` (`11/11` PASS gồm step chậm vượt `transactionTimeout` vẫn chạy qua dưới `migrationTimeout`, và step vượt `migrationTimeout` ném `TransactionTimeoutException`, rollback `PRAGMA user_version`, poison `tx`, khôi phục `PRAGMA foreign_keys = ON`).

## P3. Kiểm tra ADR trùng số (`b3cae80`)
- **Kết quả rà soát:** Thư mục `docs/adr/` có đúng 16 file từ `0001` đến `0016` (`0` trùng số, `0` khoảng trống); mọi tiêu đề `# ADR-XXXX:` đều khớp tên file, tất cả tham chiếu `docs/adr/...` và `ADR-XXXX` trong `docs/`, `DATABASE_DESIGN.md`, `src/`, `examples/` đều hợp lệ.
- **Bổ sung:** Thêm bảng mục lục gọn [docs/adr/README.md](adr/README.md) liệt kê đầy đủ `ADR-0001`..`ADR-0016`.

## P4. Gradle task `stressTest` và harness (`5027112`)
- **Triển khai:** Thêm `src/test/kotlin/elydabs/runtime/ConcurrencyStressTest.kt` (`@Tag("stress")`, dùng `junit-platform-launcher` có sẵn trong `libs.versions.toml` — không thêm dependency ngoài) chạy song song `4` worker threads + `1` thread nền ghi SQLite WAL (`stress-bg-load.db`) qua 6 suite concurrency (`TransactionTest`, `EconomyTransactionTest`, `DatabaseLanesAndLifecycleTest`, `FlowTest`, `MigrationTest`, `CleanupErrorsH4Test`), fail ngay nếu có test fail/abort/skip.
- **Cấu hình Gradle (`build.gradle.kts`):** `tasks.test` loại trừ cả `"benchmark"` và `"stress"`; task mới `stressTest` thuộc nhóm `verification`.
- **Cách chạy:**
  - Mặc định 50 vòng: `.\gradlew.bat stressTest --console=plain`
  - Tùy chỉnh số vòng: `.\gradlew.bat stressTest -PstressRounds=10 --console=plain`
- **Kết quả 50x mới nhất (sau P6, `534978b`):** **3,050/3,050 PASS** (`TransactionTest` 650/650, `EconomyTransactionTest` 100/100, `DatabaseLanesAndLifecycleTest` 800/800, `FlowTest` 450/450, `MigrationTest` 550/550, `CleanupErrorsH4Test` 500/500).

## P5. Observability tối thiểu (§14, `7579e27`)
- **API mới (`Observability.kt`, `DatabaseConfig.kt`, `Database.kt`):**
  - `OperationKind` (`QUERY`, `WRITE`, `TRANSACTION`, `READ_TRANSACTION`, `MIGRATION`, `STREAM`, `SCHEMA_INSPECT`), `ExecutionLane` (`WRITER`, `READER`), `OperationOutcome` (`SUCCESS`, `FAILURE`, `CANCELLED`).
  - `DatabaseEvent(kind, lane, duration, fingerprint, affectedRows, outcome, errorClass, slow, cleanupWarning)` đo thời lượng bằng `TimeSource.Monotonic` (không phụ thuộc ngoài; `fingerprintSql` chỉ giữ SQL cấu trúc và che literal `'...'` thành `'?'`, **không bao giờ ghi giá trị bind hay exception message**).
  - `ObservabilityConfig` / DSL `observability { slowQueryThreshold = 1.seconds; listener = ...; warnLogger = ... }`: cảnh báo JUL `WARNING` khi query chậm vượt ngưỡng hoặc có `cleanupWarning`; lỗi từ listener bị bắt & log cảnh báo mà không phá thao tác DB (`CancellationException` luôn được ném tiếp).
  - `Database.metrics(): DatabaseMetrics(activeOperations, writerQueueLength, rollbackCount, slowQueryCount)`.
- **Kiểm chứng:** `ObservabilityTest` (`6/6` PASS — event & lane/duration, cảnh báo slow query xác định qua `TestTimeSource`, `rollbackCount`, `writerQueueLength` đồng thời xác định bằng barrier, che tham số bind nhạy cảm, cô lập lỗi listener).

## P6. Rà soát & tách `Database.kt` (`534978b`)
- **Tách file (không đổi API hay hành vi):**
  - `Database.kt`: `1,522` → `688` dòng (`-834` dòng; giữ vòng đời `open`/`close`, API công khai `Query`/`RawQuery`/`BoundTable`, điều phối lane/observability).
  - `TransactionRunner.kt` (`291` dòng): `transaction`, `readTransaction`, `executeWriteInSlot`, `runTransactionBody`, `cleanupTransaction`, `handleCleanupFailure`.
  - `MigrationRunner.kt` (`183` dòng): `migrate`, `readUserVersion`, `checkForeignKeys`, `restoreForeignKeysOn`.
  - `StreamingRunner.kt` (`181` dòng): `streamRows`, `asFlow` collection, `activeFlowJobs` / `ensureNotInFlowCollection`.
- **Logic lặp/dư đã gọn:** Thống nhất `withInFlight`, `observeOperation`, `ensureNoActiveTransaction`, `executeCompiledWrite`, `openManagedConnection`, `ExecutionLanes.replaceDirtyConnectionWithPrimary`, và `collectCleanupError` / `collapseCleanupErrors`.

---

## Bảng commit Polish (`ea40958` → HEAD)

| Hash | Message | Mục |
|---|---|---|
| `2235cca` | `P1: heal dirty connections silently on post-commit cleanup failure` | P1 |
| `e7e90f2` | `P2: add per-step migrationTimeout and Database.migrate timeout parameter` | P2 |
| `b3cae80` | `P3: verify ADR numbering (0001-0016) and add docs/adr/README.md index` | P3 |
| `5027112` | `P4: add Gradle stressTest task and ConcurrencyStressTest harness` | P4 |
| `7579e27` | `P5: add minimal zero-dependency observability events and metrics` | P5 |
| `534978b` | `P6: audit Database.kt and extract TransactionRunner, MigrationRunner, and StreamingRunner` | P6 |
| *(HEAD)* | `Add docs/POLISH.md final report` | Báo cáo |

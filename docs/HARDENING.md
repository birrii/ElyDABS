# Báo cáo Hardening ElyDABS (H1–H10)

> **Trạng thái hiện tại:** **HOÀN TẤT TOÀN BỘ H1–H10** trên `main` (từ baseline `721eed2`). Mọi `clean check` ở root (`120/120` tests + `2/2` benchmarkTest) và 3 example (`14/14` tests), cùng **2,750/2,750** lượt stress 50x đều **PASS 100%**.

---

## 1. Bảng tổng hợp trạng thái H1–H10

| Mục | Mô tả | Trạng thái | Kết luận / Tóm tắt kiểm chứng | Commit trên `main` |
|---|---|---|---|---|
| **H1** | Interrupt trong write transaction | `DONE` | Thực nghiệm xác nhận interrupt `INSERT`/`UPDATE`/`DELETE` (`SQLITE_INTERRUPT` = 9) gây **implicit full-tx rollback** trong SQLite trong khi `conn.autoCommit` giữ `false` (khiến write sau chạy autocommit!). Đã thêm `ActiveTransaction.poison(...)` + `withImmediateCancelHook` (`ADR-0013`). | `cc38a1a` |
| **H2** | Raw SQL phá trạng thái (`db.execute` & `db.query`) | `DONE` | Thực nghiệm xác nhận `PRAGMA query_only=ON` **vẫn cho phép** `BEGIN`, `SAVEPOINT`/`RELEASE`, `COMMIT`/`END`/`ROLLBACK`, `PRAGMA query_only=OFF`, `PRAGMA foreign_keys=OFF`, `PRAGMA journal_mode=DELETE`, `PRAGMA busy_timeout`, `ATTACH`/`DETACH`. Đã chặn qua `ExecutionSqlGuard` + `ReadOnlySqlGuard` (`ADR-0015`). | `067c0a2` |
| **H3** | `transactionTimeout` trong `ExecutionConfig` | `DONE` | Thêm `transactionTimeout: Duration = 30.seconds` (`Duration.ZERO` tắt) + `TransactionTimeoutException : TransactionFailureException`, áp dụng cho `transaction`, `readTransaction`, `migrate`. Hủy block, poison tx, rollback, writer kế tiếp chạy bình thường. | `f305071` |
| **H4** | Cleanup bị nuốt lỗi (`rollback`/`autoCommit=true`/PRAGMA) | `DONE` | Bỏ `runCatching` nuốt lỗi ở `transaction`, `readTransaction`, `migrate`, `ExecutionLanes`, `asFlow`. Thêm `ConnectionSlot` + `replaceDirtyConnection` (đóng & mở lại connection sạch, hoặc chuyển `Database` sang `CLOSED` nếu mở lại thất bại, `ADR-0014`). | `557670a` |
| **H5** | Flow gọi lại database (`wal=false` & `wal=true, N` flows) | `DONE` | Tái hiện deadlock `LockTimeoutException` ở cả 2 kịch bản. Sửa bằng `activeFlowJobs` + `ScopeCoroutine` `Job.parent` walk (`ADR-0016`): fail-fast `InvalidQueryException` ngay lập tức. | `3ce0bc5` |
| **H6** | Cancel quanh `commit()` | `DONE` | Kiểm chứng xác định qua `SQLiteCommitListener.onCommit` latch: cancel lúc `commit()` đang chạy cho phép `commit()` xong (dữ liệu đã commit), caller nhận `CancellationException`, connection & lane sạch; cancel ngay trước `commit()` rollback sạch. | `c98361e` |
| **H7** | Tách `ReadOnlySqlGuard` + table-driven & fuzz tests | `DONE` | Tách `ReadOnlySqlGuard.kt` khỏi `Database.kt`; 250 nested-CTE `SELECT` fuzz cases (0 false positive) + 150 CTE DML cases đều pass. | `9470cc4` |
| **H8** | `BoundTable.updateReturning` / `deleteReturning` + examples | `DONE` | Thêm `updateReturning`/`deleteReturning`, chặn `returning(...)` trên write trả `Int`, bỏ `SELECT` dư trong Ktor/Bukkit/Kord (cùng sửa chữ câu ở `docs/REPORT.md` §4.3). | `f42966e`, `f4d7793`, `014a6b6` |
| **H9** | Microbenchmark (`query_only` & `asFlow` 100k dòng) | `DONE` | `PRAGMA query_only`: 1.22x–1.32x (<3x, giữ nguyên). `asFlow` trên `SingleThreadDispatcher`: 20.66x chậm hơn `toList()`; đã áp dụng batch `256` (`AS_FLOW_BATCH_SIZE = 256`) kéo về `69.16 ms` (**22.04x nhanh hơn**, `1.06x` vs `toList()`). | `2778ce9`, `328b2a5`, `3e562bd` |
| **H10** | Stress 50x toàn bộ concurrency tests | `DONE` | Chạy lặp 50 lần song song trên 4 luồng worker + 1 luồng tải ghi SQLite WAL nền (`TransactionTest`, `EconomyTransactionTest`, `DatabaseLanesAndLifecycleTest`, `FlowTest`, `MigrationTest`, `CleanupErrorsH4Test`): **2,750/2,750 PASS (100%, 0 failures, 0 flaky)** trong `77.62s`. | *(verified on `3e562bd`)* |

---

## 2. Chi tiết thực nghiệm & sửa lỗi theo từng mục

### H1. Interrupt trong write transaction (`DONE` — `cc38a1a`, `ADR-0013`)
- **Thực nghiệm trên `sqlite-jdbc 3.54.1.0` / SQLite `3.54.1` (`SqliteDriverExperimentsTest`):**
  - Khi interrupt một câu `INSERT`, `UPDATE`, hoặc `DELETE` đang chạy giữa chừng bên trong `BEGIN IMMEDIATE` bằng `Statement.cancel()` (`SQLITE_INTERRUPT`, code `9`):
    1. SQLite tự động **rollback toàn bộ transaction** (`SQLiteCommitListener.onRollback()` bắn 1 lần, các dòng đã ghi trước đó trong tx biến mất, khóa `RESERVED` được nhả ngay lập tức cho kết nối ngoài ghi được).
    2. `sqlite-jdbc` **không cập nhật `conn.autoCommit`**: `conn.autoCommit` vẫn trả về `false` dù SQLite (`sqlite3_get_autocommit`) đã quay về chế độ autocommit (`1`)!
    3. Mọi câu ghi kế tiếp gửi trên `conn` trong trạng thái lệch này **chạy ở chế độ autocommit và commit thẳng xuống đĩa** (nguy cơ rò ghi / mất tính nguyên tử nghiêm trọng nếu user code `catch` lỗi rồi chạy tiếp!).
    4. `conn.commit()`, `conn.rollback()`, và `conn.autoCommit = true` đều ném `SQLException` (`code=1`, `cannot commit/rollback - no transaction is active`).
  - Khi interrupt một câu `SELECT` bên trong `BEGIN IMMEDIATE`: ném `SQLITE_INTERRUPT` (`9`) nhưng SQLite **không** tự rollback (`onRollback = 0`, giữ khóa `RESERVED`, `commit()` sau đó vẫn thành công).
  - Phát hiện thêm: `Job.invokeOnCompletion` cũ chỉ bắn callback khi coroutine chuyển sang `Completed` (tức sau khi lời gọi JDBC blocking đã tự chạy xong!). Đã thay bằng `withImmediateCancelHook` (`Dispatchers.Unconfined` + `CoroutineStart.UNDISPATCHED` `awaitCancellation()`) để bắn `Statement.cancel()` ngay khi coroutine chuyển sang `Cancelling`.
- **Sửa lỗi:** `ActiveTransaction.poison(reason)` đánh dấu transaction hỏng ngay khi có cancel, timeout, hoặc `SQLITE_INTERRUPT` (`9`). Mọi thao tác kế tiếp (kể cả khi `block` bắt exception hoặc chạy trong `NonCancellable`) và `commit()` đều ném `TransactionFailureException`, kết thúc bằng rollback / thay thế connection nếu cleanup lỗi.
- **Kiểm chứng (`TransactionTest`):** 2 tests (`queryTimeout` mid-write + caught error, và `Statement.cancel` mid-write via `org.sqlite.Function` + `NonCancellable`) đều PASS.
- **ADR:** `docs/adr/0013-transaction-interrupt-poisoning.md`.

### H3. Transaction timeout (`DONE` — `f305071`)
- **Thay đổi (`DatabaseConfig.kt`, `Exceptions.kt`, `Database.kt`):**
  - Thêm `transactionTimeout: Duration = 30.seconds` vào `ExecutionConfig` và `ExecutionConfigBuilder` (từ chối giá trị âm; `Duration.ZERO` để tắt).
  - Thêm `TransactionTimeoutException : TransactionFailureException` (phân biệt rạch ròi với `LockTimeoutException` và `QueryFailureException`).
  - Áp dụng đồng nhất trong `Database.runTransactionBody` cho `db.transaction`, `db.readTransaction` và `db.migrate` bằng wall-clock timer trên `Dispatchers.Default` (tránh bị virtual clock trong `runTest` cắt ngang sai): khi hết hạn, poison `tx`, cancel `bodyJob`, rollback, trả lane, và ném `TransactionTimeoutException` (vẫn bảo toàn `CancellationException` từ ngoài và `TimeoutCancellationException` từ `withTimeout` của user bên trong block).
- **Kiểm chứng (`TransactionTest`):** Test block giữ writer lane bằng `delay(5.seconds)` với `transactionTimeout = 100.milliseconds` xác nhận rollback sạch, writer thứ hai chạy thành công ngay sau đó, `readTransaction` và `migrate` cùng tuân thủ timeout, và `Duration.ZERO` tắt timeout.
- **Tài liệu:** Đã cập nhật `DATABASE_DESIGN.md` mục 10 & 11 kèm cảnh báo không làm I/O ngoài DB bên trong block transaction.

### H4. Cleanup bị nuốt lỗi (`DONE` — `557670a`, `ADR-0014`)
- **Thay đổi (`ExecutionLanes.kt`, `Database.kt`):**
  - Gỡ bỏ `runCatching` nuốt lỗi quanh `rollback()`, `autoCommit = true`, `PRAGMA foreign_keys = ON` (`migrate`), `PRAGMA query_only = OFF` (`runOnLane`, `asFlow`), và `rs.close()`/`ps.close()` (`asFlow`).
  - Dùng `ExecutionLanes.ConnectionSlot` thay cho tham chiếu `Connection` cố định: khi cleanup thất bại hoặc connection bị đóng bất thường khi `Database` đang `OPEN`, `replaceDirtyConnection(slot, cause)` đóng connection bẩn và mở connection mới qua `JdbcAdapter.openSqliteConnection(..., initHook = ...)`. Nếu mở lại thất bại, `Database` chuyển hẳn sang `CLOSED` (fail-closed). Nếu thao tác chính thành công thì ném lỗi cleanup; nếu thao tác chính đã ném lỗi (hoặc `CancellationException`) thì gắn lỗi cleanup qua `addSuppressed`.
- **Kiểm chứng (`CleanupErrorsH4Test`):** 6/6 tests dựng lỗi xác định (đóng connection ngầm bên trong `transaction`, `readTransaction`, `wal=false` read, `asFlow` trên cả `wal=true`/`wal=false`, `migrate(disableForeignKeys = true)`, và giả lập reopen thất bại để xác minh chuyển `DatabaseState.CLOSED`).
- **ADR:** `docs/adr/0014-cleanup-error-handling-and-connection-healing.md`.

### H6. Cancel quanh `commit()` (`DONE` — `c98361e`)
- **Thực nghiệm xác định (`TransactionTest` — 2 tests dùng `SQLiteCommitListener.onCommit` + `CountDownLatch`):**
  - **Cancel đúng lúc `commit()` đang chạy trong SQLite:** `Connection.commit()` hoàn tất ghi dữ liệu xuống đĩa (`rowCount = 1`), `finally` kiểm tra `committed == true` nên bỏ qua `rollback()`, vẫn khôi phục `autoCommit = true` trong `NonCancellable`, và caller nhận **`CancellationException`** (không bị nuốt). Toàn bộ `activeOperations == 0`, `!isWriterLocked`, `availableReaderPermits == 2`, và các transaction rollback/commit kế tiếp hoạt động bình thường.
  - **Cancel ngay trước `commit()`:** SQLite rollback (`rowCount = 0`), caller nhận `CancellationException`, lane và connection sạch.
- **Tài liệu:** Đã cập nhật `DATABASE_DESIGN.md` mục 11 nêu rõ khi cancel quanh `commit()`, caller nhận `CancellationException` nhưng dữ liệu có thể đã được commit.

### H7. Tách `ReadOnlySqlGuard` (`DONE` — `9470cc4`)
- **Thay đổi:** Tách token scanner và bộ kiểm tra `PRAGMA` từ `Database.kt` ra `src/main/kotlin/elydabs/runtime/ReadOnlySqlGuard.kt`, giữ nguyên hành vi cũ.
- **Test mới:** `src/test/kotlin/elydabs/runtime/ReadOnlySqlGuardTest.kt` gồm table-driven test và fuzz test xác định với comment (`--`, `/* ... */`), quoted identifier (`"..."`, `` `...` ``, `[...]`), string literal (`'...'`), `REPLACE(...)` vs `REPLACE INTO`, và 250 trường hợp `SELECT` với CTE lồng nhau (**0 false positive**), 150 trường hợp CTE DML bị chặn.

### H2. Raw SQL phá trạng thái kết nối & transaction (`DONE` — `067c0a2`, `ADR-0015`)
- **Thí nghiệm trên `sqlite-jdbc 3.54.1.0` / SQLite `3.54.1` (file tạm, cả `wal = false` lẫn `wal = true`, ngoài & trong `BEGIN IMMEDIATE`):**

| Nhóm lệnh | Câu lệnh thử nghiệm | `PRAGMA query_only = ON` (raw JDBC) | `db.query` (`ReadOnlySqlGuard`) | `db.execute` (`ExecutionSqlGuard`) |
|---|---|---|---|---|
| Điều khiển tx | `BEGIN` | **CHO PHÉP** (mở deferred tx) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| Điều khiển tx | `BEGIN IMMEDIATE` | **CHẶN** (`SQLITE_READONLY`, code 8) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| Điều khiển tx | `SAVEPOINT` / `RELEASE` | **CHO PHÉP** (cả trong & ngoài tx) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| Điều khiển tx | `COMMIT` / `END` / `ROLLBACK` | **CHO PHÉP** (trong tx -> phá `autoCommit=false`) | **TỪ CHỐI** (`CASE ... END` vẫn pass) | **TỪ CHỐI** (`CASE ... END` & trigger `BEGIN ... END` vẫn pass) |
| PRAGMA đột biến | `PRAGMA query_only = OFF` | **CHO PHÉP** (tắt `query_only`!) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| PRAGMA đột biến | `PRAGMA foreign_keys = OFF` | **CHO PHÉP** (no-op trong tx) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| PRAGMA đột biến | `PRAGMA journal_mode = DELETE` | **CHO PHÉP** (đổi file WAL về `delete`) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| PRAGMA đột biến | `busy_timeout`, `temp_store`, `cache_size`, `defer_foreign_keys`, `wal_checkpoint(TRUNCATE)`, `shrink_memory` | **CHO PHÉP** | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| PRAGMA đột biến | `PRAGMA synchronous = OFF` | **CHO PHÉP** ngoài tx (`SQLITE_ERROR` trong tx) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| PRAGMA đột biến | `PRAGMA user_version = 77`, `PRAGMA optimize` | **CHẶN** (`SQLITE_READONLY`, code 8) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| PRAGMA chỉ đọc | `PRAGMA query_only`, `PRAGMA table_info(...)` | **CHO PHÉP** | **CHO PHÉP** (theo ADR-0010) | **TỪ CHỐI** (`InvalidQueryException`; dùng `db.query`) |
| Attach / bảo trì | `ATTACH DATABASE ... AS aux` / `DETACH` | **CHO PHÉP** (`INSERT INTO aux` bị code 8 khi `query_only=ON`) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| Bảo trì | `VACUUM`, `VACUUM INTO`, `ANALYZE`, `REINDEX` | **CHẶN** (`SQLITE_READONLY` hoặc `SQLITE_ERROR` trong tx) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| Extension | `SELECT load_extension(...)` / `"load_extension"(...)` | **CHẶN** (`SQLITE_ERROR` code 1 `not authorized`) | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`) |
| Multi-statement | `SELECT 1; PRAGMA ...` / `INSERT ...; INSERT ...` | Driver chỉ chạy lệnh đầu, âm thầm bỏ đuôi | **TỪ CHỐI** (`InvalidQueryException`) | **TỪ CHỐI** (`InvalidQueryException`; giữ nguyên `;` trong thân `CREATE TRIGGER ... BEGIN ...; ... END`) |

- **Sửa lỗi:** Chia sẻ `SqlScanner` trong `ReadOnlySqlGuard.kt`, siết `ReadOnlySqlGuard` (`db.query`) và thêm `src/main/kotlin/elydabs/runtime/ExecutionSqlGuard.kt` (`db.execute`). Nội bộ `Database.migrate()` tiếp tục gọi JDBC `Statement` trực tiếp cho `PRAGMA user_version` và `disableForeignKeys`.
- **ADR:** `docs/adr/0015-raw-sql-execution-and-query-guards.md`.

### H5. Flow gọi lại database (`DONE` — `3ce0bc5`, `ADR-0016`)
- **Tái hiện trước khi sửa:**
  - `(a) wal = false`: collector gọi `db.query` hoặc `db.execute` bên trong `asFlow().collect { ... }` deadlock trên `writerMutex` cho tới `LockTimeoutException`.
  - `(b) wal = true, readers = 2`: 2 coroutine chạy `asFlow().collect` song song chiếm hết 2 reader permits, mỗi collector gọi `db.query` dẫn tới deadlock chéo tới `LockTimeoutException`.
- **Sửa lỗi:** Đăng ký `ScopeCoroutine` `Job` của từng `collect` (bọc bởi `coroutineScope { ... }`) vào `Database.activeFlowJobs` (theo identity của `Database`), dọn trong `finally`. Trước mọi thao tác (`runTracked`, `transaction`, `readTransaction`, `migrate`, `streamRows`), `ensureNotInFlowCollection` duyệt chuỗi `Job.parent`; nếu gặp job thuộc `activeFlowJobs` thì ném ngay `InvalidQueryException` giải thích nguy cơ deadlock. Cách dùng `Job` thay cho `CoroutineContext.Element` tránh vi phạm `SafeCollector` invariant khi ghép `map`/`filter`/`transform`/`take`, và vẫn cho phép gọi sang một `Database` khác. *(Lưu ý: nếu người dùng tự đặt `.flowOn(...)` hoặc `.buffer(...)` giữa `asFlow()` và `.collect`, `ChannelFlow` tách cây Job nên downstream collector chạy ngoài chuỗi parent.)*
- **ADR:** `docs/adr/0016-flow-collection-reentrancy-guard.md`.

### H8. `BoundTable.updateReturning` & `deleteReturning` (`DONE` — `f42966e`, `f4d7793`)
- **Thay đổi core (`f42966e`):** Thêm `BoundTable.updateReturning(block)` và `BoundTable.deleteReturning(block)` (bắt buộc `returning(...)` không rỗng, kiểm tra capability `RETURNING` SQLite >= `3.35.0`), và thêm `rejectReturningInNonReturningWrite` cho các hàm ghi trả `Int` (`insert`, `insertOrIgnore`, `insertAndGetKey`, `upsert`, `update`, `updateAll`, `delete`, `deleteAll`) để báo `InvalidQueryException` thay vì lỗi JDBC khó hiểu.
- **Cập nhật 3 examples (`f4d7793`):**
  - `examples/ktor` (`UserService.kt`): `updateDisplayName`, `recordLogin` dùng `updateReturning` (bỏ `SELECT` thừa).
  - `examples/bukkit` (`HomeEconomyService.kt`): `ensureAccount` dùng `upsertReturning`; `pay` dùng `updateReturning` cho cả debit & credit (bỏ `SELECT` thừa).
  - `examples/kord` (`BotDataService.kt`): `awardXp` dùng `upsertReturning` (bỏ `SELECT` trước/sau cộng dồn khi cập nhật XP).
- **Sửa báo cáo trước (`014a6b6`):** Sửa câu ở `docs/REPORT.md` §4.3 từ `"rollback toàn bộ khi lỗi"` thành `"rollback bước bị lỗi, các bước trước giữ nguyên"`.

### H9. Benchmark đo thực tế (`DONE` — `da65902`, `HardeningBenchmarkTest.kt`)
- **Thiết lập:** Không thêm dependency; dùng `System.nanoTime()`, SQLite file tạm, có warmup, lấy median 3 lượt đo.
- **(i) Đọc với và không có `PRAGMA query_only = ON/OFF` (5,000 point reads, warmup 1,000):**
  - `wal = false` ngoài tx: WITH PRAGMA `426.72 ms` (`11,717 reads/s`) vs WITHOUT `350.34 ms` (`14,272 reads/s`) → **1.22x**.
  - `wal = false` trong `db.transaction`: WITH PRAGMA `147.33 ms` (`33,937 reads/s`) vs WITHOUT `111.43 ms` (`44,873 reads/s`) → **1.32x**.
  - `wal = true` trong `db.transaction`: WITH PRAGMA `142.19 ms` (`35,165 reads/s`) vs WITHOUT `115.71 ms` (`43,210 reads/s`) → **1.23x**.
  - Raw JDBC trong tx (cô lập thuần chi phí 2 `PRAGMA`): WITH `32.62 ms` (`153,267 reads/s`) vs WITHOUT `6.16 ms` (`811,438 reads/s`) → **5.29x**.
  - **Kết luận (i):** Chi phí end-to-end chỉ `1.22x–1.32x` (< ngưỡng 3x) → giữ nguyên bảo vệ `PRAGMA query_only`.
- **(ii) `asFlow()` per-row dispatcher hop vs `toList()` trên 100,000 dòng:**
  - Collector `Dispatchers.Default`: `toList()` `82.69 ms` (`1,209,398 rows/s`) vs `asFlow()` 1-row hop `143.32 ms` (`697,738 rows/s`, **1.73x**); batch `256` `70.93 ms` (`1,409,857 rows/s`).
  - Collector `SingleThreadDispatcher` (mô phỏng main/event-loop thread): `toList()` `73.79 ms` (`1,355,217 rows/s`) vs `asFlow()` 1-row hop `1,524.61 ms` (`65,590 rows/s`, **20.66x chậm hơn — vượt ngưỡng 3x!**).
  - So sánh kích thước batch trên `SingleThreadDispatcher`: `batch=16` `137.60 ms` (`11.08x`), `batch=64` `114.97 ms` (`13.26x`), **`batch=256` `70.57 ms` (`1,417,067 rows/s`, nhanh hơn `21.60x`, ngang `toList()`)**, `batch=1024` `67.41 ms` (`22.62x`).
  - **Đề xuất & áp dụng (`3e562bd`):** Batch materialize tối đa `256` dòng mỗi lần nhảy `withContext(disp)` trong `Database.streamRows` + `JdbcAdapter.fetchStreamingBatch` (`AS_FLOW_BATCH_SIZE = 256`, dừng ngay khi `batch.size < 256` để bỏ hop EOF thừa). Bộ nhớ chặn cứng tối đa 256 snapshot, vẫn giữ backpressure ở `emit` và dừng sớm qua `take(n)` / cancellation.
  - **Đo lại sau sửa (`3e562bd`):**
    - `Dispatchers.Default`: `asFlow()` **`74.59 ms`** (`1,340,583 rows/s`) vs `toList()` `77.52 ms` → **0.96x**.
    - `SingleThreadDispatcher`: `asFlow()` **`69.16 ms`** (`1,445,977 rows/s`) vs `toList()` `65.49 ms` → **1.06x** (**nhanh hơn 22.04x** so với trước khi sửa!).

### H10. Stress 50x toàn bộ concurrency tests dưới tải (`DONE`)
- **Thiết lập:** Chạy lặp 50 vòng đầy đủ qua JUnit Platform `Launcher` trên **4 worker threads song song** kết hợp **1 thread nền ghi WAL liên tục (`h10-bg-sqlite-load`)** trên commit `3e562bd`.
- **Kết quả (`77.62s` wall time):** **2,750/2,750 PASS (100% pass rate, 0 failures, 0 aborted, 0 skipped, 0 test flaky):**

| Test Class | Vòng lặp | Pass / Tổng | Fail | CPU sum (s) |
|---|---:|---:|---:|---:|
| `TransactionTest` | 50/50 | **650 / 650** | 0 | 82.72 |
| `EconomyTransactionTest` | 50/50 | **100 / 100** | 0 | 47.70 |
| `DatabaseLanesAndLifecycleTest` | 50/50 | **800 / 800** | 0 | 104.90 |
| `FlowTest` | 50/50 | **450 / 450** | 0 | 25.10 |
| `MigrationTest` | 50/50 | **450 / 450** | 0 | 19.86 |
| `CleanupErrorsH4Test` | 50/50 | **300 / 300** | 0 | 17.97 |
| **Tổng H10** | **50/50** | **2,750 / 2,750 (100%)** | **0** | **298.25** |

---

## 3. Kiểm chứng tổng thể cuối đợt Hardening

- **Root (`.\gradlew.bat clean check --console=plain`):** **23 test classes, 120/120 PASS** trong `23.93s` (`@Tag("benchmark")` tách sang `.\gradlew.bat benchmarkTest` — **2/2 PASS**, `16s`).
- **`examples/ktor` (`.\gradlew.bat clean check --console=plain`):** **1 test class, 6/6 PASS** trong `9.77s`.
- **`examples/bukkit` (`.\gradlew.bat clean check --console=plain`):** **1 test class, 5/5 PASS** + `verifyShadowJar` (`4,316,858` bytes, `2,229` entries) trong `13.88s`. *(Chưa smoke test trên server Paper thật.)*
- **`examples/kord` (`.\gradlew.bat clean check --console=plain`):** **1 test class, 3/3 PASS** trong `7.45s`. *(Không kết nối Discord Gateway thật.)*
- **Tổng hợp:** **26 test classes, 134/134 PASS** (+ 2/2 benchmark tests + 2,750/2,750 stress tests).

---

## 4. Bảng commit Hardening (`721eed2` → HEAD)

| Hash | Message | Mục |
|---|---|---|
| `9470cc4` | `H7: extract ReadOnlySqlGuard with table-driven and fuzz tests` | H7 |
| `067c0a2` | `H2: enforce ExecutionSqlGuard and harden ReadOnlySqlGuard with ADR-0015` | H2 |
| `3ce0bc5` | `Guard asFlow() collection against re-entrant DB calls (H5)` | H5 |
| `f42966e` | `Add BoundTable.updateReturning and deleteReturning with returning guards (H8)` | H8 |
| `f4d7793` | `Use updateReturning and upsertReturning in examples to drop redundant SELECTs (H8)` | H8 |
| `014a6b6` | `Fix migration rollback wording in docs/REPORT.md section 4.3` | Sửa `REPORT.md` §4.3 |
| `4edbbf1` | `Initialize docs/HARDENING.md with H7, H2, H5, H8, and H9` | Báo cáo |
| `2778ce9` | `Add H9 microbenchmarks (PRAGMA query_only and asFlow batching)` | H9 |
| `328b2a5` | `Exclude benchmark tag from test and add benchmarkTest task` | H9 |
| `cc38a1a` | `H1: poison ActiveTransaction on interrupt/timeout and fire cancel hook immediately` | H1 |
| `f305071` | `H3: add configurable transactionTimeout for transaction, readTransaction, and migrate` | H3 |
| `557670a` | `H4: replace swallowed cleanup runCatching with dirty connection replacement and ADR-0014` | H4 |
| `c98361e` | `H6: add deterministic cancel-around-commit tests using SQLiteCommitListener` | H6 |
| `3e562bd` | `Batch asFlow row materialization (batchSize=256) in JdbcAdapter and Database` | H9 (tối ưu >3x) |
| `9084ae2` | `Update DATABASE_DESIGN.md sections 10, 11, and 12 for H1-H9` | Doc sync |
| `aa04fa7` | `Update docs/HARDENING.md with H1, H3, H4, H6, and H9 batching results` | Báo cáo |
| *(HEAD)* | `Finalize docs/HARDENING.md with H10 stress and verification totals` | Báo cáo cuối |

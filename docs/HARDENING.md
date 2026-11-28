# Báo cáo Hardening ElyDABS (H1–H10)

> **Trạng thái hiện tại:** Đang thực hiện đợt Hardening sau review từ baseline `721eed2`. Đã hoàn tất và hợp nhất lên `main`: **H7**, **H2**, **H5**, **H8**, **H9** (đo xong). Đang hoàn tất **H1, H3, H4, H6** và chạy stress **H10**.

---

## 1. Bảng tổng hợp trạng thái H1–H10

| Mục | Mô tả | Trạng thái | Kết luận / Tóm tắt kiểm chứng | Commit trên `main` |
|---|---|---|---|---|
| **H1** | Interrupt trong write transaction | `IN_PROGRESS` | Đang thực nghiệm `sqlite-jdbc 3.54.1.0` & triển khai poison `ActiveTransaction` | — |
| **H2** | Raw SQL phá trạng thái (`db.execute` & `db.query`) | `DONE` | Thực nghiệm xác nhận `PRAGMA query_only=ON` **vẫn cho phép** `BEGIN`, `SAVEPOINT`/`RELEASE`, `COMMIT`/`END`/`ROLLBACK`, `PRAGMA query_only=OFF`, `PRAGMA foreign_keys=OFF`, `PRAGMA journal_mode=DELETE`, `PRAGMA busy_timeout`, `ATTACH`/`DETACH`. Đã chặn qua `ExecutionSqlGuard` + `ReadOnlySqlGuard` (`ADR-0015`). | `067c0a2` |
| **H3** | `transactionTimeout` trong `ExecutionConfig` | `IN_PROGRESS` | Đang triển khai & test timeout trên `transaction`/`readTransaction`/`migrate` | — |
| **H4** | Cleanup bị nuốt lỗi (`rollback`/`autoCommit=true`/PRAGMA) | `IN_PROGRESS` | Đang triển khai xử lý lỗi cleanup & test xác định | — |
| **H5** | Flow gọi lại database (`wal=false` & `wal=true, N` flows) | `DONE` | Tái hiện deadlock `LockTimeoutException` ở cả 2 kịch bản. Sửa bằng `activeFlowJobs` + `ScopeCoroutine` `Job.parent` walk (`ADR-0016`): fail-fast `InvalidQueryException` ngay lập tức. | `3ce0bc5` |
| **H6** | Cancel quanh `commit()` | `IN_PROGRESS` | Đang chạy test xác định cancel đúng lúc `commit()` | — |
| **H7** | Tách `ReadOnlySqlGuard` + table-driven & fuzz tests | `DONE` | Tách `ReadOnlySqlGuard.kt` khỏi `Database.kt`; 250 nested-CTE `SELECT` fuzz cases (0 false positive) + 150 CTE DML cases đều pass. | `9470cc4` |
| **H8** | `BoundTable.updateReturning` / `deleteReturning` + examples | `DONE` | Thêm `updateReturning`/`deleteReturning`, chặn `returning(...)` trên write trả `Int`, bỏ `SELECT` dư trong Ktor/Bukkit/Kord (cùng sửa chữ câu ở `docs/REPORT.md` §4.3). | `f42966e`, `f4d7793`, `014a6b6` |
| **H9** | Microbenchmark (`query_only` & `asFlow` 100k dòng) | `DONE` (đang cân nhắc áp dụng batching 256) | `PRAGMA query_only`: 1.22x–1.32x end-to-end (<3x, giữ nguyên). `asFlow` trên `SingleThreadDispatcher`: 20.66x chậm hơn `toList()` (`1524.61 ms` vs `73.79 ms`); batch `256` kéo về `70.57 ms` (21.60x nhanh hơn). | *(chờ land `da65902`)* |
| **H10** | Stress 50x toàn bộ concurrency tests | `PENDING` | Chờ H1–H8 land hoàn chỉnh lên `main` | — |

---

## 2. Chi tiết thực nghiệm & sửa lỗi theo từng mục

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
  - **Đề xuất:** Batch materialize tối đa `256` dòng mỗi lần nhảy `withContext(disp)` trong `Database.streamRows` (bộ nhớ chặn cứng tối đa 256 snapshot, vẫn giữ backpressure ở `emit` và dừng sớm qua `take(n)` / cancellation).

package elydabs.runtime

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import java.nio.file.Path
import java.sql.DriverManager
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Repeats the core concurrency test suites across parallel worker threads under background
 * SQLite WAL contention to verify zero flakiness, deadlocks, or connection leaks.
 */
@Tag("stress")
class ConcurrencyStressTest {

    @TempDir
    lateinit var tempDir: Path

    private class ClassStats {
        val completedRounds = AtomicInteger(0)
        val passed = AtomicInteger(0)
        val total = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val cpuNanos = AtomicLong(0L)
    }

    private data class WorkItem(val round: Int, val testClass: Class<*>)

    @Test
    fun `stress all concurrency suites under parallel workers and background WAL load`() {
        val rounds = System.getProperty(ROUNDS_PROPERTY)?.toIntOrNull() ?: DEFAULT_ROUNDS
        require(rounds >= 1) { "$ROUNDS_PROPERTY must be >= 1, got $rounds" }

        val targetClasses = listOf(
            TransactionTest::class.java,
            EconomyTransactionTest::class.java,
            DatabaseLanesAndLifecycleTest::class.java,
            FlowTest::class.java,
            MigrationTest::class.java,
            CleanupErrorsH4Test::class.java,
        )

        val statsByClass = ConcurrentHashMap<Class<*>, ClassStats>()
        targetClasses.forEach { statsByClass[it] = ClassStats() }

        val abortFlag = AtomicBoolean(false)
        val firstFailure = AtomicReference<String?>(null)
        val bgRunning = AtomicBoolean(true)
        val bgWrites = AtomicLong(0L)
        val bgError = AtomicReference<Throwable?>(null)

        val bgDbPath = tempDir.resolve("stress-bg-load.db")
        val bgThread = Thread({
            runBackgroundWalLoad(bgDbPath, bgRunning, bgWrites, bgError)
        }, "stress-bg-sqlite-load")
        bgThread.start()

        val workerIds = AtomicInteger(1)
        val executor = Executors.newFixedThreadPool(WORKER_THREADS) { runnable ->
            Thread(runnable, "stress-worker-${workerIds.getAndIncrement()}")
        }
        val launcherPerThread = ThreadLocal.withInitial { LauncherFactory.create() }
        val startNs = System.nanoTime()

        try {
            val completionService = ExecutorCompletionService<Unit>(executor)
            val totalTasks = rounds * targetClasses.size
            for (round in 1..rounds) {
                for (testClass in targetClasses) {
                    val item = WorkItem(round, testClass)
                    completionService.submit {
                        executeClassRound(
                            item = item,
                            launcher = launcherPerThread.get(),
                            stats = statsByClass.getValue(testClass),
                            abortFlag = abortFlag,
                            firstFailure = firstFailure,
                        )
                    }
                }
            }

            for (i in 0 until totalTasks) {
                val future = completionService.take()
                try {
                    future.get()
                } catch (t: Throwable) {
                    firstFailure.compareAndSet(null, "Worker threw exception: ${t.stackTraceToString()}")
                    abortFlag.set(true)
                }
                if (abortFlag.get() || bgError.get() != null) {
                    executor.shutdownNow()
                    break
                }
            }
        } finally {
            executor.shutdown()
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow()
                executor.awaitTermination(10, TimeUnit.SECONDS)
            }
            bgRunning.set(false)
            bgThread.join(10_000L)
        }

        val wallSeconds = (System.nanoTime() - startNs) / 1_000_000_000.0
        bgError.get()?.let { err ->
            throw AssertionError("Background WAL writer failed: ${err.message}", err)
        }
        firstFailure.get()?.let { failure ->
            throw AssertionError("Concurrency stress failed:\n$failure")
        }

        var grandPassed = 0
        var grandTotal = 0
        var grandFailed = 0
        var grandCpuNanos = 0L

        println("=== ConcurrencyStressTest Summary (rounds=$rounds, workers=$WORKER_THREADS, bgWrites=${bgWrites.get()}, wall=${fmt(wallSeconds)}s) ===")
        for (testClass in targetClasses) {
            val s = statsByClass.getValue(testClass)
            val passed = s.passed.get()
            val total = s.total.get()
            val failed = s.failed.get()
            val cpuSec = s.cpuNanos.get() / 1_000_000_000.0
            grandPassed += passed
            grandTotal += total
            grandFailed += failed
            grandCpuNanos += s.cpuNanos.get()
            println(
                "  ${testClass.simpleName}: ${s.completedRounds.get()}/$rounds rounds | $passed/$total passed | $failed failed | cpu=${fmt(cpuSec)}s",
            )
            assertEquals(rounds, s.completedRounds.get(), "${testClass.simpleName} did not complete all $rounds rounds")
            assertTrue(total > 0, "${testClass.simpleName} executed 0 tests")
            assertEquals(0, failed, "${testClass.simpleName} had failures")
            assertEquals(total, passed, "${testClass.simpleName} had non-passing tests")
        }
        println("  TOTAL: $grandPassed/$grandTotal passed, $grandFailed failed, cpuSum=${fmt(grandCpuNanos / 1_000_000_000.0)}s, wall=${fmt(wallSeconds)}s")

        assertTrue(grandTotal > 0, "Expected stress harness to execute tests")
        assertEquals(0, grandFailed)
        assertEquals(grandTotal, grandPassed)
    }

    private fun executeClassRound(
        item: WorkItem,
        launcher: org.junit.platform.launcher.Launcher,
        stats: ClassStats,
        abortFlag: AtomicBoolean,
        firstFailure: AtomicReference<String?>,
    ) {
        if (abortFlag.get()) return
        val t0 = System.nanoTime()
        val request = LauncherDiscoveryRequestBuilder.request()
            .selectors(selectClass(item.testClass))
            .build()

        val listener = object : TestExecutionListener {
            override fun executionSkipped(testIdentifier: TestIdentifier, reason: String) {
                if (!testIdentifier.isTest) return
                stats.total.incrementAndGet()
                stats.failed.incrementAndGet()
                firstFailure.compareAndSet(
                    null,
                    "Skipped test in ${item.testClass.simpleName} round ${item.round}: ${testIdentifier.displayName} ($reason)",
                )
                abortFlag.set(true)
            }

            override fun executionFinished(
                testIdentifier: TestIdentifier,
                testExecutionResult: TestExecutionResult,
            ) {
                val status = testExecutionResult.status
                if (testIdentifier.isTest) {
                    stats.total.incrementAndGet()
                    when (status) {
                        TestExecutionResult.Status.SUCCESSFUL -> stats.passed.incrementAndGet()
                        TestExecutionResult.Status.FAILED,
                        TestExecutionResult.Status.ABORTED,
                        -> {
                            stats.failed.incrementAndGet()
                            val detail = testExecutionResult.throwable
                                .map { it.stackTraceToString() }
                                .orElse("no throwable")
                            firstFailure.compareAndSet(
                                null,
                                "${status.name} in ${item.testClass.simpleName} round ${item.round} (${testIdentifier.displayName}):\n$detail",
                            )
                            abortFlag.set(true)
                        }
                    }
                } else if (status != TestExecutionResult.Status.SUCCESSFUL) {
                    stats.failed.incrementAndGet()
                    val detail = testExecutionResult.throwable
                        .map { it.stackTraceToString() }
                        .orElse("no throwable")
                    firstFailure.compareAndSet(
                        null,
                        "Container ${status.name} in ${item.testClass.simpleName} round ${item.round} (${testIdentifier.displayName}):\n$detail",
                    )
                    abortFlag.set(true)
                }
            }
        }

        launcher.execute(request, listener)
        stats.cpuNanos.addAndGet(System.nanoTime() - t0)
        if (!abortFlag.get()) {
            stats.completedRounds.incrementAndGet()
        }
    }

    private fun runBackgroundWalLoad(
        dbPath: Path,
        running: AtomicBoolean,
        writes: AtomicLong,
        error: AtomicReference<Throwable?>,
    ) {
        try {
            DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("PRAGMA journal_mode=WAL")
                    st.execute("PRAGMA synchronous=NORMAL")
                    st.execute("PRAGMA busy_timeout=5000")
                    st.execute(
                        "CREATE TABLE IF NOT EXISTS bg_load (id INTEGER PRIMARY KEY AUTOINCREMENT, seq INTEGER NOT NULL, payload TEXT NOT NULL)",
                    )
                }
                conn.prepareStatement("INSERT INTO bg_load (seq, payload) VALUES (?, ?)").use { insert ->
                    conn.prepareStatement("DELETE FROM bg_load WHERE id <= ?").use { trim ->
                        var seq = 0L
                        while (running.get()) {
                            seq++
                            insert.setLong(1, seq)
                            insert.setString(2, "bg-wal-$seq")
                            insert.executeUpdate()
                            writes.incrementAndGet()
                            if (seq % 200L == 0L) {
                                trim.setLong(1, seq - 100L)
                                trim.executeUpdate()
                            }
                            Thread.sleep(1L)
                        }
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (t: Throwable) {
            if (running.get()) {
                error.compareAndSet(null, t)
            }
        }
    }

    private fun fmt(value: Double): String = String.format(Locale.US, "%.2f", value)

    private companion object {
        const val ROUNDS_PROPERTY = "elydabs.stress.rounds"
        const val DEFAULT_ROUNDS = 50
        const val WORKER_THREADS = 4
    }
}

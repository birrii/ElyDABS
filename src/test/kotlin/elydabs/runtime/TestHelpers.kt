package elydabs.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Runs a coroutine test on real wall-clock [Dispatchers.Default] (no runBlocking) for real JDBC I/O. */
internal fun runRealTimeTest(
    timeout: Duration = 30.seconds,
    block: suspend CoroutineScope.() -> Unit,
) = runTest(timeout = timeout) {
    withContext(Dispatchers.Default, block)
}

package elydabs.example.ktor

import elydabs.query.asc
import elydabs.query.eq
import elydabs.runtime.DatabaseState
import elydabs.runtime.database
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class KtorUserServiceTest {

    @TempDir
    lateinit var tempDir: Path

    private fun runRealTimeTest(block: suspend CoroutineScope.() -> Unit): TestResult = runTest(timeout = 30.seconds) {
        withContext(Dispatchers.Default, block)
    }

    @Test
    fun `lifecycle opens database on startup and closes deterministically on ApplicationStopping`() = runRealTimeTest {
        val dbPath = tempDir.resolve("nested/lifecycle.db")
        val started = CompletableDeferred<Unit>()
        lateinit var service: UserService

        val app = TestApplication {
            application {
                service = userServiceModule(
                    dbPath = dbPath,
                    onStarted = { started.complete(Unit) },
                )
            }
        }
        try {
            app.start()
            withTimeout(5.seconds) { started.await() }
            assertTrue(service.isReady)
            assertEquals(DatabaseState.OPEN, service.db.state)

            val response = app.client.get("/users")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("[]", response.bodyAsText())
        } finally {
            app.stop()
            withTimeout(5.seconds) { service.awaitClosed() }
        }

        assertEquals(DatabaseState.CLOSED, service.db.state)
    }

    @Test
    fun `crud and audit happy paths persist via real sqlite`() = runRealTimeTest {
        val dbPath = tempDir.resolve("happy.db")
        lateinit var service: UserService

        val app = TestApplication {
            application {
                service = userServiceModule(dbPath = dbPath)
            }
        }
        try {
            app.start()

            val createResp = app.client.post("/users") {
                setBody(FormDataContent(Parameters.build {
                    append("username", "alice")
                    append("displayName", "Alice")
                }))
            }
            assertEquals(HttpStatusCode.Created, createResp.status)
            assertTrue(createResp.bodyAsText().contains(""""username":"alice""""))
            assertTrue(createResp.bodyAsText().contains(""""loginCount":0"""))

            val listResp = app.client.get("/users")
            assertEquals(HttpStatusCode.OK, listResp.status)
            assertTrue(listResp.bodyAsText().contains(""""username":"alice""""))

            val getResp = app.client.get("/users/alice")
            assertEquals(HttpStatusCode.OK, getResp.status)
            assertTrue(getResp.bodyAsText().contains(""""displayName":"Alice""""))

            val updateResp = app.client.put("/users/alice") {
                setBody(FormDataContent(Parameters.build {
                    append("displayName", "Alice Cooper")
                }))
            }
            assertEquals(HttpStatusCode.OK, updateResp.status)
            assertTrue(updateResp.bodyAsText().contains(""""displayName":"Alice Cooper""""))

            val login1Resp = app.client.post("/users/alice/login")
            assertEquals(HttpStatusCode.OK, login1Resp.status)
            assertTrue(login1Resp.bodyAsText().contains(""""loginCount":1"""))

            val login2Resp = app.client.post("/users/alice/login")
            assertEquals(HttpStatusCode.OK, login2Resp.status)
            assertTrue(login2Resp.bodyAsText().contains(""""loginCount":2"""))

            val auditResp = app.client.get("/users/alice/audit")
            assertEquals(HttpStatusCode.OK, auditResp.status)
            val auditBody = auditResp.bodyAsText()
            assertTrue(auditBody.contains(""""action":"USER_CREATED""""))
            assertTrue(auditBody.contains(""""action":"USER_UPDATED""""))
            assertEquals(2, Regex(""""action":"USER_LOGIN"""").findAll(auditBody).count())
        } finally {
            app.stop()
            withTimeout(5.seconds) { service.awaitClosed() }
        }
    }

    @Test
    fun `failure paths return 400 404 and 409 appropriately`() = runRealTimeTest {
        val dbPath = tempDir.resolve("failures.db")
        lateinit var service: UserService

        val app = TestApplication {
            application {
                service = userServiceModule(dbPath = dbPath)
            }
        }
        try {
            app.start()

            // 400 on blank username/displayName
            assertEquals(HttpStatusCode.BadRequest, app.client.post("/users").status)
            assertEquals(
                HttpStatusCode.BadRequest,
                app.client.post("/users") {
                    setBody(FormDataContent(Parameters.build {
                        append("username", "   ")
                        append("displayName", "Valid")
                    }))
                }.status,
            )

            // Seed user
            assertEquals(
                HttpStatusCode.Created,
                app.client.post("/users") {
                    setBody(FormDataContent(Parameters.build {
                        append("username", "bob")
                        append("displayName", "Bob")
                    }))
                }.status,
            )

            // 409 on duplicate username
            assertEquals(
                HttpStatusCode.Conflict,
                app.client.post("/users") {
                    setBody(FormDataContent(Parameters.build {
                        append("username", "bob")
                        append("displayName", "Bob Duplicate")
                    }))
                }.status,
            )

            // 400 on blank displayName for PUT
            assertEquals(
                HttpStatusCode.BadRequest,
                app.client.put("/users/bob") {
                    setBody(FormDataContent(Parameters.build {
                        append("displayName", " ")
                    }))
                }.status,
            )

            // 404 on missing user across GET/PUT/login/audit
            assertEquals(HttpStatusCode.NotFound, app.client.get("/users/missing").status)
            assertEquals(HttpStatusCode.NotFound, app.client.get("/users/missing/audit").status)
            assertEquals(
                HttpStatusCode.NotFound,
                app.client.put("/users/missing") {
                    setBody(FormDataContent(Parameters.build {
                        append("displayName", "Nobody")
                    }))
                }.status,
            )
            assertEquals(HttpStatusCode.NotFound, app.client.post("/users/missing/login").status)
        } finally {
            app.stop()
            withTimeout(5.seconds) { service.awaitClosed() }
        }
    }

    @Test
    fun `GET routes execute on reader lane without blocking behind an active writer transaction`() = runRealTimeTest {
        val dbPath = tempDir.resolve("reader-lane.db")
        lateinit var service: UserService

        val app = TestApplication {
            application {
                service = userServiceModule(dbPath = dbPath)
            }
        }
        try {
            app.start()
            service.createUser("alice", "Alice")

            val writerEntered = CompletableDeferred<Unit>()
            val releaseWriter = CompletableDeferred<Unit>()
            val writerJob = launch {
                service.db.transaction {
                    writerEntered.complete(Unit)
                    releaseWriter.await()
                }
            }
            withTimeout(5.seconds) { writerEntered.await() }

            // All three GET routes must complete immediately on the WAL reader lane while writer lock is held.
            withTimeout(5.seconds) {
                assertEquals(HttpStatusCode.OK, app.client.get("/users").status)
                assertEquals(HttpStatusCode.OK, app.client.get("/users/alice").status)
                assertEquals(HttpStatusCode.OK, app.client.get("/users/alice/audit").status)
            }

            releaseWriter.complete(Unit)
            withTimeout(5.seconds) { writerJob.join() }
        } finally {
            app.stop()
            withTimeout(5.seconds) { service.awaitClosed() }
        }
    }

    @Test
    fun `client disconnect cancels Ktor request coroutine while appScope write completes and persists`() = runRealTimeTest {
        val dbPath = tempDir.resolve("cancel-cio.db")
        val writeEntered = CompletableDeferred<Unit>()
        val allowCommit = CompletableDeferred<Unit>()
        val writeCommitted = CompletableDeferred<Unit>()
        val requestCancelled = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        lateinit var service: UserService

        val server = embeddedServer(CIO, port = 0) {
            service = userServiceModule(
                dbPath = dbPath,
                onStarted = { started.complete(Unit) },
                onBeforeLoginCommit = {
                    writeEntered.complete(Unit)
                    allowCommit.await()
                },
                onLoginCommitted = {
                    writeCommitted.complete(Unit)
                },
                onRequestCancelled = {
                    requestCancelled.complete(Unit)
                },
            )
        }

        server.start(wait = false)
        try {
            withTimeout(5.seconds) { started.await() }
            service.createUser("alice", "Alice")

            val port = server.engine.resolvedConnectors().first().port
            Socket("127.0.0.1", port).use { socket ->
                val out = socket.getOutputStream()
                val req = "POST /users/alice/login HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n"
                out.write(req.toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                // Wait until appScope write is inside db.transaction before commit
                withTimeout(5.seconds) { writeEntered.await() }
                // Close raw TCP socket mid-flight; HttpRequestLifecycle cancels the Ktor request coroutine
            }

            withTimeout(5.seconds) { requestCancelled.await() }
            assertFalse(writeCommitted.isCompleted)

            // Let appScope critical write finish and commit
            allowCommit.complete(Unit)
            withTimeout(5.seconds) { writeCommitted.await() }

            val user = service.getUser("alice")
            assertEquals(1L, user?.loginCount)
            val audit = service.getAuditTrail("alice")
            assertEquals(listOf("USER_CREATED", "USER_LOGIN"), audit?.map { it.action })
        } finally {
            allowCommit.complete(Unit)
            server.stop(1000, 2000)
            withTimeout(5.seconds) { service.awaitClosed() }
        }

        // Verify persistence on a fresh Database instance after server shutdown
        val reopened = database { sqlite(dbPath) }
        reopened.open()
        try {
            val row = reopened.table(Users).select { where { Users.username eq "alice" } }.singleOrNull()
            assertEquals(1L, row?.get(Users.loginCount))
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `ApplicationStopping drains in-flight appScope write before closing database`() = runRealTimeTest {
        val dbPath = tempDir.resolve("shutdown-drain.db")
        val writeEntered = CompletableDeferred<Unit>()
        val allowCommit = CompletableDeferred<Unit>()
        val writeCommitted = CompletableDeferred<Unit>()
        val stoppingFired = CompletableDeferred<Unit>()
        lateinit var service: UserService

        val app = TestApplication {
            application {
                service = userServiceModule(
                    dbPath = dbPath,
                    onBeforeLoginCommit = {
                        writeEntered.complete(Unit)
                        allowCommit.await()
                    },
                    onLoginCommitted = {
                        writeCommitted.complete(Unit)
                    },
                )
                monitor.subscribe(ApplicationStopping) {
                    stoppingFired.complete(Unit)
                }
            }
        }

        try {
            app.start()
            service.createUser("bob", "Bob")

            val requestJob = async {
                runCatching { app.client.post("/users/bob/login") }
            }
            withTimeout(5.seconds) { writeEntered.await() }

            // Trigger ApplicationStopping while the appScope critical write is still in-flight
            val stopJob = launch {
                app.stop()
            }
            withTimeout(5.seconds) { stoppingFired.await() }

            // New app-scoped writes must be rejected once shutdown begins
            assertFailsWith<ServiceShuttingDownException> {
                service.recordLogin("bob")
            }

            // Database must NOT close before the in-flight appScope write drains
            assertFalse(writeCommitted.isCompleted)
            assertEquals(DatabaseState.OPEN, service.db.state)

            allowCommit.complete(Unit)
            withTimeout(5.seconds) {
                writeCommitted.await()
                stopJob.join()
                service.awaitClosed()
            }
            requestJob.await()
        } finally {
            allowCommit.complete(Unit)
            app.stop()
            withTimeout(5.seconds) { service.awaitClosed() }
        }

        assertEquals(DatabaseState.CLOSED, service.db.state)

        // Verify the drained write persisted on a fresh Database instance
        val reopened = database { sqlite(dbPath) }
        reopened.open()
        try {
            val row = reopened.table(Users).select { where { Users.username eq "bob" } }.singleOrNull()
            assertEquals(1L, row?.get(Users.loginCount))
            val actions = reopened.table(AuditEvents).select {
                where { AuditEvents.username eq "bob" }
                orderBy(AuditEvents.createdAt.asc())
            }.map { it[AuditEvents.action] }.toList()
            assertEquals(listOf("USER_CREATED", "USER_LOGIN"), actions)
        } finally {
            reopened.close()
        }
    }
}

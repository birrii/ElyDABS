package elydabs.example.ktor

import elydabs.query.AffectedRowsMismatchException
import elydabs.query.ConstraintViolationException
import elydabs.query.DatabaseClosedException
import elydabs.runtime.Database
import elydabs.runtime.database
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.nio.file.Files
import java.nio.file.Path

suspend fun Application.userServiceModule(
    dbPath: Path,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    onStarted: (() -> Unit)? = null,
    onBeforeLoginCommit: (suspend (String) -> Unit)? = null,
    onLoginCommitted: ((String) -> Unit)? = null,
    onRequestCancelled: ((String) -> Unit)? = null,
): UserService {
    dbPath.parent?.let { Files.createDirectories(it) }
    val db: Database = database {
        sqlite(dbPath)
    }
    val service = UserService(
        db = db,
        dispatcher = dispatcher,
        onBeforeLoginCommit = onBeforeLoginCommit,
        onLoginCommitted = onLoginCommitted,
    )

    monitor.subscribe(ApplicationStarted) {
        service.markReady()
        onStarted?.invoke()
    }
    monitor.subscribe(ApplicationStopping) {
        service.initiateShutdown()
    }

    try {
        db.open()
        service.initSchema()
    } catch (e: Throwable) {
        service.initiateShutdown()
        throw e
    }

    install(HttpRequestLifecycle) {
        cancelCallOnClose = true
    }

    routing {
        get("/users") {
            val all = service.listUsers()
            call.respondJson(HttpStatusCode.OK, usersToJson(all))
        }

        get("/users/{username}") {
            val username = call.parameters["username"]?.takeIf { it.isNotBlank() }
                ?: return@get call.respondError(HttpStatusCode.BadRequest, "username is required")
            val user = service.getUser(username)
                ?: return@get call.respondError(HttpStatusCode.NotFound, "User '$username' not found")
            call.respondJson(HttpStatusCode.OK, user.toJson())
        }

        get("/users/{username}/audit") {
            val username = call.parameters["username"]?.takeIf { it.isNotBlank() }
                ?: return@get call.respondError(HttpStatusCode.BadRequest, "username is required")
            val events = service.getAuditTrail(username)
                ?: return@get call.respondError(HttpStatusCode.NotFound, "User '$username' not found")
            call.respondJson(HttpStatusCode.OK, auditEventsToJson(events))
        }

        post("/users") {
            val params = call.readInputParameters()
            val username = params["username"]?.trim().orEmpty()
            val displayName = params["displayName"]?.trim().orEmpty()
            if (username.isEmpty() || username.length > 64 || displayName.isEmpty() || displayName.length > 100) {
                return@post call.respondError(
                    HttpStatusCode.BadRequest,
                    "Valid username (1..64 chars) and displayName (1..100 chars) are required",
                )
            }
            try {
                val created = service.createUser(username, displayName)
                call.respondJson(HttpStatusCode.Created, created.toJson())
            } catch (_: ConstraintViolationException) {
                call.respondError(HttpStatusCode.Conflict, "User '$username' already exists")
            } catch (_: DatabaseClosedException) {
                call.respondError(HttpStatusCode.ServiceUnavailable, "Database is closing or closed")
            }
        }

        put("/users/{username}") {
            val username = call.parameters["username"]?.takeIf { it.isNotBlank() && it.length <= 64 }
                ?: return@put call.respondError(HttpStatusCode.BadRequest, "Valid username is required")
            val params = call.readInputParameters()
            val displayName = params["displayName"]?.trim().orEmpty()
            if (displayName.isEmpty() || displayName.length > 100) {
                return@put call.respondError(HttpStatusCode.BadRequest, "Valid displayName (1..100 chars) is required")
            }
            try {
                val updated = service.updateDisplayName(username, displayName)
                call.respondJson(HttpStatusCode.OK, updated.toJson())
            } catch (_: AffectedRowsMismatchException) {
                call.respondError(HttpStatusCode.NotFound, "User '$username' not found")
            } catch (_: ServiceShuttingDownException) {
                call.respondError(HttpStatusCode.ServiceUnavailable, "Service is shutting down")
            } catch (_: DatabaseClosedException) {
                call.respondError(HttpStatusCode.ServiceUnavailable, "Database is closing or closed")
            }
        }

        post("/users/{username}/login") {
            val username = call.parameters["username"]?.takeIf { it.isNotBlank() && it.length <= 64 }
                ?: return@post call.respondError(HttpStatusCode.BadRequest, "Valid username is required")
            try {
                val updated = service.recordLogin(username)
                call.respondJson(HttpStatusCode.OK, updated.toJson())
            } catch (e: CancellationException) {
                onRequestCancelled?.invoke(username)
                throw e
            } catch (_: AffectedRowsMismatchException) {
                call.respondError(HttpStatusCode.NotFound, "User '$username' not found")
            } catch (_: ServiceShuttingDownException) {
                call.respondError(HttpStatusCode.ServiceUnavailable, "Service is shutting down")
            } catch (_: DatabaseClosedException) {
                call.respondError(HttpStatusCode.ServiceUnavailable, "Database is closing or closed")
            }
        }
    }

    return service
}

fun main() {
    val dbPath = Path.of("data/users.db")
    embeddedServer(CIO, port = 8080) {
        userServiceModule(dbPath)
    }.start(wait = true)
}

private suspend fun ApplicationCall.readInputParameters(): Parameters =
    if (request.contentType().match(ContentType.Application.FormUrlEncoded)) {
        receiveParameters()
    } else {
        request.queryParameters
    }

private suspend fun ApplicationCall.respondJson(status: HttpStatusCode, json: String) {
    respondText(json, ContentType.Application.Json, status)
}

private suspend fun ApplicationCall.respondError(status: HttpStatusCode, message: String) {
    respondJson(status, """{"error":"${escapeJson(message)}"}""")
}

private fun UserRecord.toJson(): String =
    """{"username":"${escapeJson(username)}","displayName":"${escapeJson(displayName)}","loginCount":$loginCount,"updatedAt":"$updatedAt"}"""

private fun usersToJson(users: List<UserRecord>): String =
    users.joinToString(prefix = "[", postfix = "]", separator = ",") { it.toJson() }

private fun AuditRecord.toJson(): String =
    """{"id":"$id","username":"${escapeJson(username)}","action":"${escapeJson(action)}","createdAt":"$createdAt"}"""

private fun auditEventsToJson(events: List<AuditRecord>): String =
    events.joinToString(prefix = "[", postfix = "]", separator = ",") { it.toJson() }

private fun escapeJson(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
        }
    }
}

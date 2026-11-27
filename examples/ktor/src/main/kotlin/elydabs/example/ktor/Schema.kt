package elydabs.example.ktor

import elydabs.schema.Table
import java.time.Instant
import java.util.UUID

object Users : Table("users") {
    val username by varchar(64).primaryKey()
    val displayName by varchar(100, "display_name")
    val loginCount by long("login_count").default(0L)
    val updatedAt by instant("updated_at")
}

object AuditEvents : Table("audit_events") {
    val id by uuid().primaryKey()
    val username by varchar(64)
    val action by varchar(64)
    val createdAt by instant("created_at")
}

data class UserRecord(
    val username: String,
    val displayName: String,
    val loginCount: Long,
    val updatedAt: Instant,
)

data class AuditRecord(
    val id: UUID,
    val username: String,
    val action: String,
    val createdAt: Instant,
)

package elydabs.example.bukkit.domain

import elydabs.schema.PrimaryKey
import elydabs.schema.Table
import java.time.Instant
import java.util.UUID

object Accounts : Table("accounts") {
    val uuid by uuid().primaryKey()
    val name by varchar(16)
    val balance by long().default(0L)
    val updatedAt by instant("updated_at")
}

object Homes : Table("homes") {
    val owner by uuid()
    val name by varchar(32)
    val world by varchar(64)
    val x by double()
    val y by double()
    val z by double()
    val yaw by double()
    val pitch by double()
    val updatedAt by instant("updated_at")

    override val primaryKey: PrimaryKey = compositeKey(owner, name)
}

object Ledger : Table("ledger") {
    val id by uuid().primaryKey()
    val senderUuid by uuid("sender_uuid")
    val receiverUuid by uuid("receiver_uuid")
    val amount by long()
    val createdAt by instant("created_at")
}

data class LocationSnapshot(
    val world: String,
    val x: Double,
    val y: Double,
    val z: Double,
    val yaw: Double,
    val pitch: Double,
)

data class HomeRecord(
    val owner: UUID,
    val name: String,
    val location: LocationSnapshot,
    val updatedAt: Instant,
)

data class AccountRecord(
    val uuid: UUID,
    val name: String,
    val balance: Long,
    val updatedAt: Instant,
)

data class LedgerEntry(
    val id: UUID,
    val senderUuid: UUID,
    val receiverUuid: UUID,
    val amount: Long,
    val createdAt: Instant,
)

sealed interface TransferResult {
    data class Success(
        val ledgerId: UUID,
        val senderBalance: Long,
        val receiverBalance: Long,
        val amount: Long,
        val createdAt: Instant,
    ) : TransferResult

    data object InvalidAmount : TransferResult
    data object SelfTransfer : TransferResult
    data object SenderNotFound : TransferResult
    data object ReceiverNotFound : TransferResult
    data object InsufficientFunds : TransferResult
    data object BalanceOverflow : TransferResult
}

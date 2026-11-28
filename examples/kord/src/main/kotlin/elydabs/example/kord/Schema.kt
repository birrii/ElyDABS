package elydabs.example.kord

import elydabs.schema.PrimaryKey
import elydabs.schema.Table
import java.time.Instant

object GuildConfigs : Table("guild_configs") {
    val guildId by long("guild_id").primaryKey()
    val xpPerMessage by long("xp_per_message").default(15L)
    val announceChannelId by long("announce_channel_id").nullable()
    val updatedAt by instant("updated_at")
}

object UserXp : Table("user_xp") {
    val guildId by long("guild_id")
    val userId by long("user_id")
    val xp by long().default(0L)
    val level by int().default(1)
    val updatedAt by instant("updated_at")

    override val primaryKey: PrimaryKey = compositeKey(guildId, userId)
}

data class GuildConfigRecord(
    val guildId: Long,
    val xpPerMessage: Long,
    val announceChannelId: Long?,
    val updatedAt: Instant,
)

data class UserXpRecord(
    val guildId: Long,
    val userId: Long,
    val xp: Long,
    val level: Int,
    val updatedAt: Instant,
)

data class XpAwardResult(
    val record: UserXpRecord,
    val leveledUp: Boolean,
    val announceChannelId: Long?,
)

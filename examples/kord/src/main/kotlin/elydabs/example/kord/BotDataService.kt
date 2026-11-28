package elydabs.example.kord

import elydabs.query.Row
import elydabs.query.and
import elydabs.query.asc
import elydabs.query.desc
import elydabs.query.eq
import elydabs.query.plus
import elydabs.runtime.Database
import elydabs.runtime.Page
import elydabs.runtime.migrations
import java.time.Instant
import java.time.temporal.ChronoUnit

class BotDataService(
    val db: Database,
    private val onBeforeDbWork: (suspend () -> Unit)? = null,
) {
    private val configs = db.table(GuildConfigs)
    private val userXp = db.table(UserXp)

    suspend fun initSchema() {
        db.migrate(SCHEMA_MIGRATIONS)
    }

    suspend fun getGuildConfig(guildId: Long): GuildConfigRecord {
        onBeforeDbWork?.invoke()
        val existing = configs.select {
            where { GuildConfigs.guildId eq guildId }
        }.map { it.toGuildConfigRecord() }.singleOrNull()
        return existing ?: GuildConfigRecord(
            guildId = guildId,
            xpPerMessage = DEFAULT_XP_PER_MESSAGE,
            announceChannelId = null,
            updatedAt = Instant.EPOCH,
        )
    }

    suspend fun upsertGuildConfig(
        guildId: Long,
        xpPerMessage: Long,
        announceChannelId: Long?,
    ): GuildConfigRecord {
        require(xpPerMessage > 0L) { "xpPerMessage must be positive: $xpPerMessage" }
        onBeforeDbWork?.invoke()
        val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        db.transaction {
            configs.upsert(GuildConfigs.guildId) {
                this[GuildConfigs.guildId] = guildId
                this[GuildConfigs.xpPerMessage] = xpPerMessage
                this[GuildConfigs.announceChannelId] = announceChannelId
                this[GuildConfigs.updatedAt] = now
                onConflictUpdate {
                    set(GuildConfigs.xpPerMessage, xpPerMessage)
                    set(GuildConfigs.announceChannelId, announceChannelId)
                    set(GuildConfigs.updatedAt, now)
                }
            }
        }
        return GuildConfigRecord(guildId, xpPerMessage, announceChannelId, now)
    }

    suspend fun awardXp(guildId: Long, userId: Long, customDelta: Long? = null): XpAwardResult {
        if (customDelta != null) require(customDelta > 0L) { "customDelta must be positive: $customDelta" }
        onBeforeDbWork?.invoke()
        val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        return db.transaction {
            configs.insertOrIgnore {
                this[GuildConfigs.guildId] = guildId
                this[GuildConfigs.xpPerMessage] = DEFAULT_XP_PER_MESSAGE
                this[GuildConfigs.announceChannelId] = null
                this[GuildConfigs.updatedAt] = now
            }
            val cfg = configs.select {
                where { GuildConfigs.guildId eq guildId }
            }.map { it.toGuildConfigRecord() }.singleOrNull()!!

            val delta = customDelta ?: cfg.xpPerMessage
            val previous = userXp.select {
                where { (UserXp.guildId eq guildId) and (UserXp.userId eq userId) }
            }.map { it.toUserXpRecord() }.singleOrNull()
            val previousLevel = previous?.level ?: 1

            userXp.upsert(UserXp.guildId, UserXp.userId) {
                this[UserXp.guildId] = guildId
                this[UserXp.userId] = userId
                this[UserXp.xp] = delta
                this[UserXp.level] = levelForXp(delta)
                this[UserXp.updatedAt] = now
                onConflictUpdate {
                    set(UserXp.xp, UserXp.xp + delta)
                    set(UserXp.updatedAt, now)
                }
            }

            val updatedXp = userXp.select {
                where { (UserXp.guildId eq guildId) and (UserXp.userId eq userId) }
            }.map { it[UserXp.xp] }.singleOrNull()!!
            val computedLevel = levelForXp(updatedXp)
            if (computedLevel != previousLevel) {
                userXp.update {
                    set(UserXp.level, computedLevel)
                    where { (UserXp.guildId eq guildId) and (UserXp.userId eq userId) }
                }
            }

            XpAwardResult(
                record = UserXpRecord(guildId, userId, updatedXp, computedLevel, now),
                leveledUp = computedLevel > previousLevel,
                announceChannelId = cfg.announceChannelId,
            )
        }
    }

    suspend fun getUserXp(guildId: Long, userId: Long): UserXpRecord? {
        onBeforeDbWork?.invoke()
        return userXp.select {
            where { (UserXp.guildId eq guildId) and (UserXp.userId eq userId) }
        }.map { it.toUserXpRecord() }.singleOrNull()
    }

    suspend fun leaderboard(guildId: Long, page: Int = 1, pageSize: Int = 10): Page<UserXpRecord> {
        onBeforeDbWork?.invoke()
        return userXp.select {
            where { UserXp.guildId eq guildId }
            orderBy(UserXp.xp.desc(), UserXp.userId.asc())
        }.map { it.toUserXpRecord() }.page(page = page, pageSize = pageSize)
    }

    private fun Row.toGuildConfigRecord(): GuildConfigRecord = GuildConfigRecord(
        guildId = this[GuildConfigs.guildId],
        xpPerMessage = this[GuildConfigs.xpPerMessage],
        announceChannelId = this[GuildConfigs.announceChannelId],
        updatedAt = this[GuildConfigs.updatedAt],
    )

    private fun Row.toUserXpRecord(): UserXpRecord = UserXpRecord(
        guildId = this[UserXp.guildId],
        userId = this[UserXp.userId],
        xp = this[UserXp.xp],
        level = this[UserXp.level],
        updatedAt = this[UserXp.updatedAt],
    )

    companion object {
        const val DEFAULT_XP_PER_MESSAGE = 15L

        fun levelForXp(xp: Long): Int = 1 + (xp / 100L).toInt()

        val SCHEMA_MIGRATIONS = migrations {
            version(1) {
                execute(
                    """
                    CREATE TABLE guild_configs (
                        guild_id INTEGER NOT NULL,
                        xp_per_message INTEGER NOT NULL DEFAULT 15,
                        announce_channel_id INTEGER,
                        updated_at INTEGER NOT NULL,
                        PRIMARY KEY (guild_id)
                    )
                    """.trimIndent(),
                )
                execute(
                    """
                    CREATE TABLE user_xp (
                        guild_id INTEGER NOT NULL,
                        user_id INTEGER NOT NULL,
                        xp INTEGER NOT NULL DEFAULT 0,
                        level INTEGER NOT NULL DEFAULT 1,
                        updated_at INTEGER NOT NULL,
                        PRIMARY KEY (guild_id, user_id),
                        FOREIGN KEY (guild_id) REFERENCES guild_configs(guild_id)
                    )
                    """.trimIndent(),
                )
                execute("CREATE INDEX idx_user_xp_leaderboard ON user_xp(guild_id, xp DESC, user_id ASC)")
            }
        }
    }
}

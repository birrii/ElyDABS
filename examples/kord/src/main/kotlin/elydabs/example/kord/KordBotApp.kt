package elydabs.example.kord

import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.ActionInteractionBehavior
import dev.kord.core.behavior.interaction.response.DeferredPublicMessageInteractionResponseBehavior
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.event.interaction.GuildChatInputCommandInteractionCreateEvent
import dev.kord.core.on
import elydabs.runtime.database
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/**
 * Minimal abstraction over Kord's deferred interaction response lifecycle (§15.2):
 * Discord requires acknowledging slash commands within ~3 seconds, so any handler
 * performing database I/O calls [defer] BEFORE running database queries, then calls
 * [respond] once the query finishes.
 */
interface DeferredInteractionResponder {
    suspend fun defer()
    suspend fun respond(message: String)
}

internal class KordDeferredResponder(
    private val interaction: ActionInteractionBehavior,
) : DeferredInteractionResponder {
    private var deferred: DeferredPublicMessageInteractionResponseBehavior? = null

    override suspend fun defer() {
        deferred = interaction.deferPublicResponse()
    }

    override suspend fun respond(message: String) {
        val handle = deferred ?: error("defer() must be called before respond()")
        handle.respond { content = message }
    }
}

class BotCommandHandler(
    private val service: BotDataService,
) {
    suspend fun handleRank(guildId: Long, userId: Long, responder: DeferredInteractionResponder) {
        // Always defer BEFORE touching the database to stay within Discord's 3-second ack window
        responder.defer()
        val record = service.getUserXp(guildId, userId)
        if (record == null) {
            responder.respond("No XP recorded yet.")
        } else {
            responder.respond("Level ${record.level} (${record.xp} XP)")
        }
    }

    suspend fun handleLeaderboard(guildId: Long, page: Int, responder: DeferredInteractionResponder) {
        responder.defer()
        val result = service.leaderboard(guildId, page = page, pageSize = 5)
        if (result.items.isEmpty()) {
            responder.respond("Leaderboard page $page is empty.")
        } else {
            val body = result.items.mapIndexed { idx, row ->
                "${(page - 1) * 5 + idx + 1}. <@${row.userId}> — Level ${row.level} (${row.xp} XP)"
            }.joinToString("\n")
            responder.respond(body)
        }
    }

    suspend fun handleSetConfig(
        guildId: Long,
        xpPerMessage: Long,
        announceChannelId: Long?,
        responder: DeferredInteractionResponder,
    ) {
        responder.defer()
        val saved = service.upsertGuildConfig(guildId, xpPerMessage, announceChannelId)
        responder.respond("Updated guild config: xpPerMessage=${saved.xpPerMessage}, announceChannel=${saved.announceChannelId ?: "none"}")
    }
}

/**
 * Entry point wiring Kord with ElyDABS lifecycle (never invoked in tests; no live Discord connection).
 */
suspend fun runKordBot(token: String, dbPath: Path) {
    val db = database {
        sqlite(dbPath) {
            wal = true
            readers = 3
            busyTimeout = 5.seconds
        }
    }
    db.open()
    val service = BotDataService(db)
    try {
        service.initSchema()
        val handler = BotCommandHandler(service)
        val kord = Kord(token)

        kord.on<GuildChatInputCommandInteractionCreateEvent> {
            val guildId = interaction.guildId.value.toLong()
            val userId = interaction.user.id.value.toLong()
            val responder = KordDeferredResponder(interaction)
            when (interaction.command.rootName) {
                "rank" -> handler.handleRank(guildId, userId, responder)
                "leaderboard" -> handler.handleLeaderboard(guildId, page = 1, responder)
                "config" -> {
                    val xp = interaction.command.integers["xp"] ?: BotDataService.DEFAULT_XP_PER_MESSAGE
                    val channelId = interaction.command.channels["channel"]?.id?.value?.toLong()
                    handler.handleSetConfig(guildId, xp, channelId, responder)
                }
            }
        }

        try {
            kord.login()
        } finally {
            kord.shutdown()
        }
    } finally {
        db.close()
    }
}

package elydabs.example.kord

import elydabs.runtime.database
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class KordBotDataTest {

    @TempDir
    lateinit var tempDir: Path

    private fun openDb(name: String = "kord-test.db") = database {
        sqlite(tempDir.resolve(name)) {
            wal = true
            readers = 2
            busyTimeout = 5.seconds
        }
    }

    @Test
    fun `guild config upsert XP leveling pagination and schema drift check work on real SQLite`() = runTest {
        val db = openDb("kord-crud.db")
        db.open()
        try {
            val service = BotDataService(db)
            service.initSchema()

            // Verify declared tables match migrated SQLite schema cleanly
            val drift = db.schema.check(GuildConfigs, UserXp)
            assertTrue(drift.isClean, "Expected clean schema, got: ${drift.drifts}")

            val guildA = 1001L
            val guildB = 2002L
            val defaultCfg = service.getGuildConfig(guildA)
            assertEquals(BotDataService.DEFAULT_XP_PER_MESSAGE, defaultCfg.xpPerMessage)
            assertNull(defaultCfg.announceChannelId)

            val updatedCfg = service.upsertGuildConfig(guildA, xpPerMessage = 60L, announceChannelId = 9999L)
            assertEquals(60L, updatedCfg.xpPerMessage)
            assertEquals(9999L, updatedCfg.announceChannelId)

            // First award: 60 XP -> Level 1 (no level-up)
            val r1 = service.awardXp(guildA, userId = 10L)
            assertEquals(60L, r1.record.xp)
            assertEquals(1, r1.record.level)
            assertFalse(r1.leveledUp)

            // Second award: 120 XP -> Level 2 (leveledUp = true)
            val r2 = service.awardXp(guildA, userId = 10L)
            assertEquals(120L, r2.record.xp)
            assertEquals(2, r2.record.level)
            assertTrue(r2.leveledUp)
            assertEquals(9999L, r2.announceChannelId)

            // Separate guild has independent XP and default config
            val otherGuild = service.awardXp(guildB, userId = 10L)
            assertEquals(BotDataService.DEFAULT_XP_PER_MESSAGE, otherGuild.record.xp)
            assertNull(otherGuild.announceChannelId)

            // Leaderboard pagination via Phase 6 Query.page()
            service.awardXp(guildA, userId = 20L, customDelta = 250L)
            service.awardXp(guildA, userId = 30L, customDelta = 50L)
            val p1 = service.leaderboard(guildA, page = 1, pageSize = 2)
            assertEquals(listOf(20L, 10L), p1.items.map { it.userId })
            assertTrue(p1.hasNext)
            val p2 = service.leaderboard(guildA, page = 2, pageSize = 2)
            assertEquals(listOf(30L), p2.items.map { it.userId })
            assertFalse(p2.hasNext)
        } finally {
            db.close()
        }
    }

    @Test
    fun `50 concurrent XP awards preserve exact total XP without lost updates`() = runTest {
        val db = openDb("kord-concurrent-xp.db")
        db.open()
        try {
            val service = BotDataService(db)
            service.initSchema()
            service.upsertGuildConfig(guildId = 500L, xpPerMessage = 10L, announceChannelId = null)

            coroutineScope {
                List(50) {
                    async(Dispatchers.Default) {
                        service.awardXp(guildId = 500L, userId = 77L)
                    }
                }.awaitAll()
            }

            val finalRec = service.getUserXp(guildId = 500L, userId = 77L)!!
            assertEquals(500L, finalRec.xp)
            assertEquals(6, finalRec.level)
        } finally {
            db.close()
        }
    }

    @Test
    fun `command handler defers Discord interaction BEFORE slow DB query runs`() = runTest {
        val db = openDb("kord-defer.db")
        db.open()
        try {
            val dbStarted = CompletableDeferred<Unit>()
            val allowDbContinue = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()

            val service = BotDataService(
                db = db,
                onBeforeDbWork = {
                    events += "db_start"
                    dbStarted.complete(Unit)
                    allowDbContinue.await()
                },
            )
            service.initSchema()

            // Seed data directly before installing handler test
            val seedService = BotDataService(db)
            seedService.awardXp(guildId = 42L, userId = 7L, customDelta = 240L)

            val deferDone = CompletableDeferred<Unit>()
            val responder = object : DeferredInteractionResponder {
                var responseText: String? = null
                override suspend fun defer() {
                    events += "defer"
                    deferDone.complete(Unit)
                }
                override suspend fun respond(message: String) {
                    events += "respond"
                    responseText = message
                }
            }

            val handler = BotCommandHandler(service)
            coroutineScope {
                val job = async(Dispatchers.Default) {
                    handler.handleRank(guildId = 42L, userId = 7L, responder = responder)
                }

                // Interaction is acknowledged (deferred) BEFORE DB work finishes
                deferDone.await()
                dbStarted.await()
                assertEquals(listOf("defer", "db_start"), events)
                assertNull(responder.responseText)

                // Release slow DB query -> responder sends final follow-up message
                allowDbContinue.complete(Unit)
                job.await()
            }

            assertEquals(listOf("defer", "db_start", "respond"), events)
            assertEquals("Level 3 (240 XP)", responder.responseText)
        } finally {
            db.close()
        }
    }
}

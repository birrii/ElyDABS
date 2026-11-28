package elydabs.example.bukkit.plugin

import elydabs.example.bukkit.domain.HomeEconomyService
import elydabs.example.bukkit.domain.InvalidHomeNameException
import elydabs.example.bukkit.domain.ServiceNotReadyException
import elydabs.example.bukkit.domain.ServiceShuttingDownException
import elydabs.runtime.database
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import kotlin.time.Duration.Companion.seconds

class ElyDabsExamplePlugin : JavaPlugin() {
    private val pluginJob = SupervisorJob()
    private val pluginScope = CoroutineScope(pluginJob + Dispatchers.Default + CoroutineName("elydabs-bukkit-plugin"))
    private val shutdownJob = SupervisorJob()
    private val shutdownScope = CoroutineScope(shutdownJob + Dispatchers.Default + CoroutineName("elydabs-bukkit-shutdown"))

    private val disabling = AtomicBoolean(false)

    @Volatile
    private var startupJob: Job? = null

    lateinit var service: HomeEconomyService
        private set

    override fun onEnable() {
        Class.forName("org.sqlite.JDBC")
        Files.createDirectories(dataFolder.toPath())

        val db = database {
            sqlite(dataFolder.toPath().resolve("elydabs-example.db")) {
                wal = true
                readers = 3
                busyTimeout = 5.seconds
            }
        }
        service = HomeEconomyService(db)

        server.pluginManager.registerEvents(AccountJoinListener(this, service), this)
        getCommand("sethome")?.setExecutor(SetHomeCommand(this, service))
        getCommand("home")?.setExecutor(HomeCommand(this, service))
        getCommand("delhome")?.setExecutor(DelHomeCommand(this, service))
        getCommand("balance")?.setExecutor(BalanceCommand(this, service))
        getCommand("pay")?.setExecutor(PayCommand(this, service))

        startupJob = pluginScope.launch {
            try {
                service.open()
                logger.info("ElyDABS database opened and schema initialized.")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                logger.log(Level.SEVERE, "Failed to initialize ElyDABS database", t)
            }
        }
    }

    override fun onDisable() {
        disabling.set(true)
        if (!::service.isInitialized) {
            pluginJob.cancel()
            shutdownJob.cancel()
            return
        }

        val completed = CompletableFuture<Unit>()
        shutdownScope.launch {
            try {
                runCatching { startupJob?.join() }
                service.initiateShutdown()
                service.awaitClosed()
                pluginJob.cancel()
                completed.complete(Unit)
            } catch (t: Throwable) {
                completed.completeExceptionally(t)
                if (t is CancellationException) throw t
            } finally {
                shutdownJob.cancel()
            }
        }

        try {
            completed.get(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            logger.log(Level.WARNING, "Timed out or interrupted waiting for ElyDABS shutdown", t)
            pluginJob.cancel()
        }
    }

    internal fun launchBackground(block: suspend () -> Unit) {
        if (disabling.get()) return
        pluginScope.launch {
            try {
                block()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                logger.log(Level.WARNING, "Background database task failed", t)
            }
        }
    }

    internal fun launchPlayerCommand(player: Player, block: suspend () -> Unit): Boolean {
        if (disabling.get() || !::service.isInitialized || !service.isReady) {
            player.sendMessage("Database is not ready yet. Please try again in a moment.")
            return false
        }
        val playerUuid = player.uniqueId
        pluginScope.launch {
            try {
                block()
            } catch (e: InvalidHomeNameException) {
                runOnMainThread {
                    Bukkit.getPlayer(playerUuid)?.sendMessage(e.message ?: "Invalid home name.")
                }
            } catch (_: ServiceNotReadyException) {
                runOnMainThread {
                    Bukkit.getPlayer(playerUuid)?.sendMessage("Database is not ready yet.")
                }
            } catch (_: ServiceShuttingDownException) {
                runOnMainThread {
                    Bukkit.getPlayer(playerUuid)?.sendMessage("Server is shutting down.")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                logger.log(Level.WARNING, "Database command failed for player $playerUuid", t)
                runOnMainThread {
                    Bukkit.getPlayer(playerUuid)?.sendMessage("An unexpected database error occurred.")
                }
            }
        }
        return true
    }

    internal fun runOnMainThread(block: () -> Unit) {
        Bukkit.getScheduler().runTask(this, Runnable { block() })
    }

    companion object {
        const val DEFAULT_STARTING_BALANCE = 100L
        private const val SHUTDOWN_TIMEOUT_SECONDS = 5L
    }
}

package elydabs.example.bukkit.plugin

import elydabs.example.bukkit.domain.HomeEconomyService
import elydabs.example.bukkit.domain.LocationSnapshot
import elydabs.example.bukkit.domain.TransferResult
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent

internal class AccountJoinListener(
    private val plugin: ElyDabsExamplePlugin,
    private val service: HomeEconomyService,
) : Listener {
    @EventHandler
    fun onPlayerJoin(event: PlayerJoinEvent) {
        if (!service.isReady) return
        val playerUuid = event.player.uniqueId
        val playerName = event.player.name
        plugin.launchBackground {
            service.ensureAccount(playerUuid, playerName, ElyDabsExamplePlugin.DEFAULT_STARTING_BALANCE)
        }
    }
}

internal class SetHomeCommand(
    private val plugin: ElyDabsExamplePlugin,
    private val service: HomeEconomyService,
) : CommandExecutor {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        val player = sender as? Player ?: run {
            sender.sendMessage("Only players can use /$label.")
            return true
        }
        val homeName = args.firstOrNull() ?: DEFAULT_HOME_NAME
        val uuid = player.uniqueId
        val name = player.name
        val loc = player.location
        val snapshot = LocationSnapshot(
            world = loc.world.name,
            x = loc.x,
            y = loc.y,
            z = loc.z,
            yaw = loc.yaw.toDouble(),
            pitch = loc.pitch.toDouble(),
        )

        plugin.launchPlayerCommand(player) {
            val saved = service.setHome(uuid, name, homeName, snapshot)
            plugin.runOnMainThread {
                Bukkit.getPlayer(uuid)?.sendMessage("Saved home '${saved.name}' in ${saved.location.world}.")
            }
        }
        return true
    }
}

internal class HomeCommand(
    private val plugin: ElyDabsExamplePlugin,
    private val service: HomeEconomyService,
) : CommandExecutor {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        val player = sender as? Player ?: run {
            sender.sendMessage("Only players can use /$label.")
            return true
        }
        val homeName = args.firstOrNull() ?: DEFAULT_HOME_NAME
        val uuid = player.uniqueId

        plugin.launchPlayerCommand(player) {
            val home = service.getHome(uuid, homeName)
            plugin.runOnMainThread {
                val online = Bukkit.getPlayer(uuid) ?: return@runOnMainThread
                if (home == null) {
                    online.sendMessage("Home '$homeName' not found.")
                    return@runOnMainThread
                }
                val world = Bukkit.getWorld(home.location.world)
                if (world == null) {
                    online.sendMessage("World '${home.location.world}' is not loaded.")
                    return@runOnMainThread
                }
                val target = Location(
                    world,
                    home.location.x,
                    home.location.y,
                    home.location.z,
                    home.location.yaw.toFloat(),
                    home.location.pitch.toFloat(),
                )
                online.teleportAsync(target).thenAccept { teleported ->
                    plugin.runOnMainThread {
                        val current = Bukkit.getPlayer(uuid) ?: return@runOnMainThread
                        if (teleported) {
                            current.sendMessage("Teleported to home '${home.name}'.")
                        } else {
                            current.sendMessage("Teleport to home '${home.name}' was cancelled.")
                        }
                    }
                }
            }
        }
        return true
    }
}

internal class DelHomeCommand(
    private val plugin: ElyDabsExamplePlugin,
    private val service: HomeEconomyService,
) : CommandExecutor {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        val player = sender as? Player ?: run {
            sender.sendMessage("Only players can use /$label.")
            return true
        }
        val homeName = args.firstOrNull() ?: DEFAULT_HOME_NAME
        val uuid = player.uniqueId

        plugin.launchPlayerCommand(player) {
            val deleted = service.deleteHome(uuid, homeName)
            plugin.runOnMainThread {
                val online = Bukkit.getPlayer(uuid) ?: return@runOnMainThread
                if (deleted) {
                    online.sendMessage("Deleted home '$homeName'.")
                } else {
                    online.sendMessage("Home '$homeName' not found.")
                }
            }
        }
        return true
    }
}

internal class BalanceCommand(
    private val plugin: ElyDabsExamplePlugin,
    private val service: HomeEconomyService,
) : CommandExecutor {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        val player = sender as? Player ?: run {
            sender.sendMessage("Only players can use /$label.")
            return true
        }
        val uuid = player.uniqueId
        val name = player.name

        plugin.launchPlayerCommand(player) {
            val balance = service.getBalance(uuid, name)
            plugin.runOnMainThread {
                Bukkit.getPlayer(uuid)?.sendMessage("Balance: $balance")
            }
        }
        return true
    }
}

internal class PayCommand(
    private val plugin: ElyDabsExamplePlugin,
    private val service: HomeEconomyService,
) : CommandExecutor {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        val player = sender as? Player ?: run {
            sender.sendMessage("Only players can use /$label.")
            return true
        }
        if (args.size < 2) {
            player.sendMessage("Usage: /$label <player> <amount>")
            return true
        }

        val amount = args[1].toLongOrNull()
        if (amount == null || amount <= 0L) {
            player.sendMessage("Amount must be a positive whole number.")
            return true
        }

        val senderUuid = player.uniqueId
        val senderName = player.name
        val targetOnline = Bukkit.getPlayerExact(args[0])
        val targetOffline = targetOnline ?: Bukkit.getOfflinePlayerIfCached(args[0])
        if (targetOffline == null) {
            player.sendMessage("Unknown player '${args[0]}'.")
            return true
        }
        val receiverUuid = targetOffline.uniqueId
        val receiverName = targetOffline.name ?: args[0]

        if (senderUuid == receiverUuid) {
            player.sendMessage("You cannot pay yourself.")
            return true
        }

        plugin.launchPlayerCommand(player) {
            val result = service.pay(senderUuid, senderName, receiverUuid, receiverName, amount)
            plugin.runOnMainThread {
                val onlineSender = Bukkit.getPlayer(senderUuid)
                when (result) {
                    is TransferResult.Success -> {
                        onlineSender?.sendMessage(
                            "Paid $amount to $receiverName. New balance: ${result.senderBalance}.",
                        )
                        Bukkit.getPlayer(receiverUuid)?.sendMessage(
                            "Received $amount from $senderName. New balance: ${result.receiverBalance}.",
                        )
                    }
                    TransferResult.InvalidAmount -> onlineSender?.sendMessage("Amount must be positive.")
                    TransferResult.SelfTransfer -> onlineSender?.sendMessage("You cannot pay yourself.")
                    TransferResult.SenderNotFound -> onlineSender?.sendMessage("Your account was not found.")
                    TransferResult.ReceiverNotFound -> onlineSender?.sendMessage("Recipient account '$receiverName' was not found.")
                    TransferResult.InsufficientFunds -> onlineSender?.sendMessage("Insufficient balance.")
                    TransferResult.BalanceOverflow -> onlineSender?.sendMessage("Recipient balance would overflow.")
                }
            }
        }
        return true
    }
}

private const val DEFAULT_HOME_NAME = "home"

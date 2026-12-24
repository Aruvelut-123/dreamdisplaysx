package com.dreamdisplaysx.platform.server.commands.subcommands

import com.dreamdisplaysx.platform.client.utils.literalText
import com.dreamdisplaysx.platform.server.PaperServer
import com.dreamdisplaysx.platform.server.VanillaServerState
import com.dreamdisplaysx.platform.server.managers.PlayerManager
import com.dreamdisplaysx.platform.server.utils.MessageUtil
import com.dreamdisplaysx.platform.server.utils.VanillaPermissions
import com.dreamdisplaysx.platform.server.utils.net.PacketUtil
import com.dreamdisplaysx.platform.server.utils.net.VanillaPacketUtil
import com.dreamdisplaysx.platform.server.ModLoaderOnly
import com.mojang.brigadier.context.CommandContext
import io.github.arnodoelinger.platformweaver.PaperOnly
import net.minecraft.commands.CommandSourceStack
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player

/**
 * Handles the `/display on` command. Enables display rendering for the sender or for another
 * player when the caller holds the `toggleOthers` permission.
 */
@Deprecated("This command is being replaced by UI interface. Will be removed in a future update.")
@PaperOnly
class OnCommand : SubCommand {
    override val name = "on"
    override val permission: String? = null
    override val playerOnly = false

    /** Enables displays for the sender or for another player when permitted. */
    override fun execute(sender: CommandSender, args: Array<String?>) {
        val target = resolveTarget(sender, args) ?: return
        val selfTarget = sender is Player && sender.uniqueId == target.uniqueId

        if (!selfTarget && !sender.hasPermission(PaperServer.config.permissions.toggleOthers)) {
            MessageUtil.sendMessage(sender, "displayCommandMissingPermission")
            return
        }

        if (PlayerManager.isDisplaysEnabled(target)) {
            // Re-send the authoritative state even when the server already agrees.  The client
            // keeps this preference locally, so a reconnect can leave it disabled while the
            // per-session server map has reset to enabled; `/display on` must repair that drift.
            PacketUtil.sendDisplayEnabled(target, true)
            MessageUtil.sendMessage(target, "display.already-enabled")
            if (!selfTarget) {
                MessageUtil.sendColoredMessage(
                    sender,
                    MessageUtil.formatPrintf(sender, "display.already-enabled.target", target.name)
                )
            }
            return
        }

        PlayerManager.setDisplaysEnabled(target, true)
        PacketUtil.sendDisplayEnabled(target, true)
        MessageUtil.sendMessage(target, "display.enabled")
        if (!selfTarget) {
            MessageUtil.sendColoredMessage(
                sender,
                MessageUtil.formatPrintf(sender, "display.enabled.target", target.name)
            )
        }
    }

    /** Suggests online player names when [sender] is allowed to toggle others. */
    override fun complete(sender: CommandSender, args: Array<String?>): List<String> {
        if (args.size != 2) return emptyList()
        if (!sender.hasPermission(PaperServer.config.permissions.toggleOthers)) return emptyList()
        return Bukkit.getOnlinePlayers().map { it.name }.sorted()
    }

    /** Resolves the target player from [args], defaults to [sender] when no name was given. */
    private fun resolveTarget(sender: CommandSender, args: Array<String?>): Player? {
        if (args.size == 1) {
            return sender as? Player ?: run {
                MessageUtil.sendMessage(sender, "displayWrongCommand")
                null
            }
        }
        if (args.size != 2) {
            MessageUtil.sendMessage(sender, "displayWrongCommand")
            return null
        }

        val targetName = args[1]?.trim().orEmpty()
        if (targetName.isBlank()) {
            MessageUtil.sendMessage(sender, "displayWrongCommand")
            return null
        }

        val target = Bukkit.getPlayerExact(targetName)
        if (target != null) return target

        MessageUtil.sendColoredMessage(sender, MessageUtil.formatPrintf(sender, "displayTargetNotFound", targetName))
        return null
    }
}

/**
 * Shared `Fabric` / `NeoForge` implementation of the `/display on` command.
 */
@Deprecated("This command is being replaced by UI interface. Will be removed in a future update.")
@ModLoaderOnly
object VanillaOnCommand {
    /** Enables displays for the executing player or the named [targetName], checking op-level permission for the latter. */
    fun execute(ctx: CommandContext<CommandSourceStack>, targetName: String? = null): Int {
        val self = ctx.source.entity as? ServerPlayer
        val config = VanillaServerState.config

        val target: ServerPlayer = if (targetName == null) {
            self ?: run {
                ctx.source.sendFailure(literalText("This command must be used in-game or with a player argument."))
                return 0
            }
        } else {
            ctx.source.server.playerList.getPlayerByName(targetName) ?: run {
                val msg = config.getMessageForPlayer(self, "displayTargetNotFound") as? String ?: "Player not found: %s"
                if (self != null) MessageUtil.sendColoredMessage(self, String.format(msg, targetName))
                else ctx.source.sendFailure(literalText(String.format(msg, targetName)))
                return 0
            }
        }

        val selfTarget = self?.uuid == target.uuid

        if (!selfTarget &&
            (self == null || !VanillaPermissions.has(
                self,
                config.permissions.toggleOthers,
                VanillaPermissions.Fallback.OP
            ))
        ) {
            if (self != null) MessageUtil.sendMessage(self, "displayCommandMissingPermission")
            else ctx.source.sendFailure(literalText("Missing permission."))
            return 0
        }

        if (PlayerManager.isDisplaysEnabled(target)) {
            // Keep the command idempotent and repair a client that missed the previous toggle.
            VanillaPacketUtil.sendDisplayEnabled(target, true)
            MessageUtil.sendMessage(target, "display.already-enabled")
            if (!selfTarget) {
                val msg = config.getMessageForPlayer(self, "display.already-enabled.target") as? String
                if (msg != null) MessageUtil.sendColoredMessage(self, String.format(msg, target.name.string))
            }
            return 1
        }

        PlayerManager.setDisplaysEnabled(target, true)
        VanillaPacketUtil.sendDisplayEnabled(target, true)
        MessageUtil.sendMessage(target, "display.enabled")
        if (!selfTarget) {
            val msg = config.getMessageForPlayer(self, "display.enabled.target") as? String
            if (msg != null) MessageUtil.sendColoredMessage(self, String.format(msg, target.name.string))
        }
        return 1
    }
}

package com.dreamdisplaysx.platform.server.commands.subcommands

import com.dreamdisplaysx.platform.client.utils.literalText
import com.dreamdisplaysx.api.display.geometry.SurfaceCensus
import com.dreamdisplaysx.api.display.geometry.SurfaceRole
import com.dreamdisplaysx.api.playback.model.DisplayAccess
import com.dreamdisplaysx.platform.server.*
import com.dreamdisplaysx.platform.server.api.ServerVetoes
import com.dreamdisplaysx.platform.server.compat.nmsLevelOf
import com.dreamdisplaysx.platform.server.compat.stampShipAnchor
import com.dreamdisplaysx.platform.server.datatypes.selection.PaperSelectionData
import com.dreamdisplaysx.platform.server.datatypes.selection.VanillaSelectionData
import com.dreamdisplaysx.platform.server.managers.DisplayManager
import com.dreamdisplaysx.platform.server.managers.SelectionManager
import com.dreamdisplaysx.platform.server.meta.ServerCoroutines
import com.dreamdisplaysx.platform.server.utils.MessageUtil
import com.dreamdisplaysx.platform.server.utils.RegionUtil
import com.dreamdisplaysx.platform.server.utils.VanillaPermissions
import com.dreamdisplaysx.platform.server.utils.WorldGuardRegions
import com.dreamdisplaysx.platform.server.utils.net.VanillaPacketUtil
import com.mojang.brigadier.context.CommandContext
import io.github.arnodoelinger.platformweaver.PaperOnly
import kotlinx.coroutines.launch
import net.minecraft.commands.CommandSourceStack
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
//? if >=1.19.3 {
import net.minecraft.core.registries.BuiltInRegistries
//?} else
/*import net.minecraft.core.Registry as BuiltInRegistries*/
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import org.bukkit.block.BlockFace
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import kotlin.math.abs

/**
 * Handles the `/display create` command. Used for display creation after the player has made a selection with the wand.
 * Also validates the player's current selection, enforces overlap and Y-range limits, and
 * registers the resulting display.
 */
@Deprecated("This command is being replaced by UI interface. Will be removed in a future update.")
@PaperOnly
class CreateCommand : SubCommand {
    override val name = "create"
    override val permission = PaperServer.config.permissions.create
    override val playerOnly = true

    /** Command execution logic. */
    override fun execute(sender: CommandSender, args: Array<String?>) {
        val player = (sender as? Player) ?: return

        val sel = SelectionManager.selectionPoints[player.uniqueId] as? PaperSelectionData
            ?: return MessageUtil.sendMessageWithMaterials(
                player, "noDisplayTerritories",
                PaperServer.config.settings.selectionMaterial, PaperServer.config.settings.baseMaterial
            )

        validate(
            sel,
            sendError = { key, args ->
                if (key == "noDisplayTerritories")
                    MessageUtil.sendMessageWithMaterials(
                        player,
                        key,
                        PaperServer.config.settings.selectionMaterial,
                        PaperServer.config.settings.baseMaterial
                    )
                else
                    MessageUtil.sendMessage(player, key, *args)
            },
            onWrongStructure = {
                MessageUtil.sendMessageWithMaterials(
                    player,
                    "wrongStructure",
                    PaperServer.config.settings.baseMaterial
                )
            }
        ) ?: return

        if (DisplayManager.isOverlaps(sel)) {
            MessageUtil.sendMessage(player, "displayOverlap")
            return
        }

        val region = RegionUtil.calculateRegion(requireNotNull(sel.pos1), requireNotNull(sel.pos2))
        val claimLocations = sequence {
            for (x in region.minX..region.maxX) for (y in region.minY..region.maxY) for (z in region.minZ..region.maxZ) {
                yield(org.bukkit.Location(sel.pos1!!.world, x.toDouble(), y.toDouble(), z.toDouble()))
            }
        }.asIterable()
        if (!com.dreamdisplaysx.platform.server.utils.ClaimProtection.canBuild(player, claimLocations)) {
            MessageUtil.sendMessage(player, "displayCommandMissingPermission")
            return
        }

        val maxDisplays = PaperServer.config.settings.maxDisplaysPerPlayer
        if (maxDisplays > 0 && !player.hasPermission(PaperServer.config.permissions.createBypass) &&
            DisplayManager.countOwnedBy(player.uniqueId) >= maxDisplays
        ) {
            MessageUtil.sendMessage(player, "displayLimitReached", maxDisplays)
            return
        }

        val displayData = sel.generateDisplayData()
        val pos1 = sel.pos1
        val pos2 = sel.pos2
        if (pos1 != null && pos2 != null &&
            (WorldGuardRegions.isProtectedTerritory(pos1) || WorldGuardRegions.isProtectedTerritory(pos2))
        ) {
            displayData.access = DisplayAccess.REGION
        }

        // Valkyrien Skies: remember which structure this panel rides on so the client can apply the
        // ship-to-world matrix at render time. `nmsLevelOf` returns null when VS is absent or the
        // world is not a Craft world, and `stampShipAnchor` keeps the row world-anchored in that case.
        nmsLevelOf(displayData.pos1.world)?.let { level ->
            stampShipAnchor(displayData, level, displayData.pos1.blockX, displayData.pos1.blockY, displayData.pos1.blockZ)
        }

        SelectionManager.selectionPoints.remove(player.uniqueId)

        // Optional /display create <name> - same shape / uniqueness rules as /display rename.
        val requestedName = args.getOrNull(0)
        if (requestedName != null) {
            val normalized = normalizeDisplayName(requestedName)
            if (normalized == null) {
                MessageUtil.sendMessage(player, "invalidName")
                return
            }
            if (DisplayManager.isNameTaken(normalized, displayData.id)) {
                MessageUtil.sendMessage(player, "nameTaken")
                return
            }
            displayData.name = normalized
        }

        ServerVetoes.askCreate(displayData, player.uniqueId)?.let { reason ->
            if (reason.isNotEmpty()) MessageUtil.sendColoredMessage(player, reason)
            return
        }

        DisplayManager.register(displayData)
        MessageUtil.sendMessage(player, "successfulCreation")
    }

    /**
     * Validates the player's current selection, enforces overlap and Y-range limits, and
     * registers the resulting display.
     */
    private fun validate(
        sel: PaperSelectionData,
        sendError: (String, Array<out Any>) -> Unit,
        onWrongStructure: (() -> Unit)? = null,
    ): PaperSelectionData? {
        val pos1 = sel.pos1
        val pos2 = sel.pos2
        if (!sel.isReady || pos1 == null || pos2 == null) {
            sendError("noDisplayTerritories", emptyArray())
            return null
        }

        if (pos1.world != pos2.world) {
            sendError("secondPointNotSelected", emptyArray())
            return null
        }

        val region = RegionUtil.calculateRegion(pos1, pos2)
        val face = sel.getFace()
        val (width, height, depth) = region.screenExtents(abs(face.modX), abs(face.modY), abs(face.modZ))
        if (isOversized(width, height, depth, PaperServer.config.settings.maxWidth, PaperServer.config.settings.maxHeight)) {
            sendError("structureTooLarge", arrayOf(PaperServer.config.settings.maxWidth, PaperServer.config.settings.maxHeight))
            return null
        }
        val surface = PaperSurfaces.of(PaperServer.config.settings.baseMaterial)
        val world = pos1.world
        val census = if (world == null) {
            SurfaceCensus(foreign = 1)
        } else {
            var counted = SurfaceCensus()
            for (x in region.minX..region.maxX) {
                for (y in region.minY..region.maxY) {
                    for (z in region.minZ..region.maxZ) {
                        val type = world.getBlockAt(x, y, z).type
                        val role = if (type.isAir) SurfaceRole.AIR else surface.role(type.name)
                        counted = counted.add(role)
                    }
                }
            }
            counted
        }

        val conforming = validateRegion(
            minY = region.minY,
            maxY = region.maxY,
            depth = depth,
            width = width,
            height = height,
            census = census,
            minHeight = PaperServer.config.settings.minHeight,
            minWidth = PaperServer.config.settings.minWidth,
            maxHeight = PaperServer.config.settings.maxHeight,
            maxWidth = PaperServer.config.settings.maxWidth,
            sendError = sendError,
            onWrongStructure = onWrongStructure,
        ) ?: return null
        sel.conforming = conforming
        return sel
    }
}

/** Shared `Fabric` / `NeoForge` version of the [CreateCommand]. */
@Deprecated("This command is being replaced by UI interface. Will be removed in a future update.")
@ModLoaderOnly
object VanillaCreateCommand {
    /** Command execution logic. */
    fun execute(ctx: CommandContext<CommandSourceStack>, requestedName: String?): Int {
        val player = ctx.source.entity as? ServerPlayer
            ?: return ctx.source.sendFailure(literalText("This command can only be used by a player.")).let { 0 }

        val sel = SelectionManager.selectionPoints[player.uuid] as? VanillaSelectionData
            ?: return MessageUtil.sendMessageWithMaterials(
                player,
                "noDisplayTerritories",
                VanillaServerState.config.settings.selectionMaterialId,
                VanillaServerState.config.settings.baseMaterialId
            ).let { 0 }

        validate(
            sel, ctx.source.server,
            sendError = { key, args ->
                if (key == "noDisplayTerritories")
                    MessageUtil.sendMessageWithMaterials(
                        player,
                        key,
                        VanillaServerState.config.settings.selectionMaterialId,
                        VanillaServerState.config.settings.baseMaterialId
                    )
                else
                    MessageUtil.sendMessage(player, key, *args)
            },
            onWrongStructure = {
                MessageUtil.sendMessageWithMaterials(
                    player,
                    "wrongStructure",
                    VanillaServerState.config.settings.baseMaterialId
                )
            }
        ) ?: return 0

        if (DisplayManager.isOverlaps(sel)) {
            MessageUtil.sendMessage(player, "displayOverlap")
            return 0
        }

        val maxDisplays = VanillaServerState.config.settings.maxDisplaysPerPlayer
        if (maxDisplays > 0 &&
            !VanillaPermissions.has(
                player,
                VanillaServerState.config.permissions.createBypass,
                VanillaPermissions.Fallback.OP
            ) &&
            DisplayManager.countOwnedBy(player.uuid) >= maxDisplays
        ) {
            MessageUtil.sendMessage(player, "displayLimitReached", maxDisplays)
            return 0
        }

        val displayData = sel.generateDisplayData(player.uuid)
        stampShipAnchor(
            displayData, ctx.source.level,
            displayData.pos1.x, displayData.pos1.y, displayData.pos1.z,
        )

        // Optional <name> on creation - same shape / uniqueness rules as /display rename.
        if (requestedName != null) {
            val normalized = normalizeDisplayName(requestedName)
            if (normalized == null) {
                MessageUtil.sendMessage(player, "invalidName")
                return 0
            }
            if (DisplayManager.isNameTaken(normalized, displayData.id)) {
                MessageUtil.sendMessage(player, "nameTaken")
                return 0
            }
            displayData.name = normalized
        }

        SelectionManager.selectionPoints.remove(player.uuid)

        ServerVetoes.askCreate(displayData, player.uuid)?.let { reason ->
            if (reason.isNotEmpty()) MessageUtil.sendColoredMessage(player, reason)
            return 0
        }

        DisplayManager.register(displayData)
        ServerCoroutines.io.launch { VanillaServerState.storage?.saveDisplay(displayData) }

        val receivers = DisplayManager.getReceivers(displayData, ctx.source.server)
        VanillaPacketUtil.sendDisplayInfo(receivers, displayData)

        MessageUtil.sendMessage(player, "successfulCreation")
        return 1
    }

    /**
     * Validates the player's current selection, enforces overlap and Y-range limits, and
     * registers the resulting display.
     */
    private fun validate(
        sel: VanillaSelectionData,
        server: MinecraftServer,
        sendError: (String, Array<out Any>) -> Unit,
        onWrongStructure: (() -> Unit)? = null,
    ): VanillaSelectionData? {
        if (!sel.isReady || sel.pos1 == null || sel.pos2 == null) {
            sendError("noDisplayTerritories", emptyArray())
            return null
        }

        val region = sel.region() ?: run {
            sendError("noDisplayTerritories", emptyArray())
            return null
        }

        val worldKey = sel.worldKey ?: run {
            sendError("noDisplay", emptyArray())
            return null
        }
        val level = RegionUtil.getLevelByKey(server, worldKey) ?: run {
            sendError("noDisplay", emptyArray())
            return null
        }

        val facing = sel.facing
        val (width, height, depth) = region.screenExtents(abs(facing.stepX), abs(facing.stepY), abs(facing.stepZ))
        val maxWidth = VanillaServerState.config.settings.maxWidth
        val maxHeight = VanillaServerState.config.settings.maxHeight
        if (isOversized(width, height, depth, maxWidth, maxHeight)) {
            sendError("structureTooLarge", arrayOf(maxWidth, maxHeight))
            return null
        }
        val surface = VanillaSurfaces.of(VanillaServerState.config.settings.baseMaterialId)
        var census = SurfaceCensus()
        for (x in region.minX..region.maxX) {
            for (y in region.minY..region.maxY) {
                for (z in region.minZ..region.maxZ) {
                    val blockState = level.getBlockState(BlockPos(x, y, z))
                    val role = if (blockState.isAir) {
                        SurfaceRole.AIR
                    } else {
                        surface.role(BuiltInRegistries.BLOCK.getKey(blockState.block).toString())
                    }
                    census = census.add(role)
                }
            }
        }

        val conforming = validateRegion(
            minY = region.minY,
            maxY = region.maxY,
            depth = depth,
            width = width,
            height = height,
            census = census,
            minHeight = VanillaServerState.config.settings.minHeight,
            minWidth = VanillaServerState.config.settings.minWidth,
            maxHeight = VanillaServerState.config.settings.maxHeight,
            maxWidth = VanillaServerState.config.settings.maxWidth,
            sendError = sendError,
            onWrongStructure = onWrongStructure,
        ) ?: return null
        sel.conforming = conforming
        return sel
    }
}

/**
 * True when the selection is larger than the configured display limits.
 *
 * Checked before the surface census is walked: a huge selection used to cost one block lookup per
 * block only to be rejected at the end, which is what made an oversized drag hang the server.
 */
internal fun isOversized(width: Int, height: Int, depth: Int, maxWidth: Int, maxHeight: Int): Boolean =
    width > maxWidth || height > maxHeight || depth > maxOf(maxWidth, maxHeight)

/**
 * Validates the region.
 *
 * @return whether the accepted screen wraps slabs and stairs,
 * or `null` when the selection is rejected and [sendError] has already been called.
 */
private fun validateRegion(
    minY: Int,
    maxY: Int,
    depth: Int,
    width: Int,
    height: Int,
    census: SurfaceCensus,
    minHeight: Int,
    minWidth: Int,
    maxHeight: Int,
    maxWidth: Int,
    sendError: (String, Array<out Any>) -> Unit,
    onWrongStructure: (() -> Unit)? = null,
): Boolean? {
    if (census.conforming) {
        if (depth !in 1..maxOf(maxWidth, maxHeight)) {
            sendError("structureTooLarge", arrayOf(maxWidth, maxHeight))
            return null
        }
    } else if (!census.flat) {
        onWrongStructure?.invoke() ?: sendError("wrongStructure", emptyArray())
        return null
    } else if (depth != 1) {
        sendError("structureWrongDepth", emptyArray())
        return null
    }
    if (height < minHeight || width < minWidth) {
        sendError("structureTooSmall", arrayOf(minWidth, minHeight))
        return null
    }
    if (height > maxHeight || width > maxWidth) {
        sendError("structureTooLarge", arrayOf(maxWidth, maxHeight))
        return null
    }
    if (maxY > 2047) {
        sendError("displayTooHigh", emptyArray())
        return null
    }
    if (minY < -2048) {
        sendError("displayTooLow", emptyArray())
        return null
    }
    return census.conforming
}

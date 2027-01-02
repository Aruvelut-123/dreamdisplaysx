package com.dreamdisplaysx.platform.server.utils.net

import com.dreamdisplaysx.core.protocol.common.packets.ClearCache
import com.dreamdisplaysx.core.protocol.common.packets.DisplayDelete
import com.dreamdisplaysx.core.protocol.common.packets.DisplayInfo
import com.dreamdisplaysx.core.protocol.common.packets.DisplaySync
import com.dreamdisplaysx.core.protocol.common.packets.SetDisplaysEnabled
import com.dreamdisplaysx.platform.server.datatypes.display.VanillaDisplayData
import com.dreamdisplaysx.platform.server.datatypes.sync.SyncData
import com.dreamdisplaysx.util.FacingUtil
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerPlayer
import java.util.UUID

/** Sends protocol-v2 packets for Fabric and NeoForge servers. */
object VanillaPacketUtil {
    fun sendDisplayInfo(players: List<ServerPlayer>, display: VanillaDisplayData, forced: Boolean = false) {
        players.groupBy(::supportsConforming).forEach { (supportsConforming, recipients) ->
            VanillaNetworking.adapter.sendV2(
                recipients,
                toDisplayInfo(display, forced, supportsConforming),
            )
        }
    }

    /** Sends a chunk of display infos as one v3 batch envelope (v2 fallback per player inside the adapter). */
    fun sendDisplayInfos(players: List<ServerPlayer>, displays: List<VanillaDisplayData>) {
        if (displays.isEmpty()) return
        players.groupBy(::supportsConforming).forEach { (supportsConforming, recipients) ->
            VanillaNetworking.adapter.sendV3Batch(
                recipients,
                displays.map { toDisplayInfo(it, forced = false, supportsConforming) },
            )
        }
    }

    /** Builds the wire [DisplayInfo] for [display]; shared by the single and batch send paths. */
    private fun toDisplayInfo(
        display: VanillaDisplayData,
        forced: Boolean,
        supportsConforming: Boolean,
    ) = DisplayInfo(
        id = display.id, ownerId = display.ownerId, x = display.minX, y = display.minY, z = display.minZ,
        width = display.width, height = display.height, url = display.url,
        facing = directionToFacingUtil(display.facing).toPacket().toInt(), isSync = display.isSync,
        lang = display.lang, isLocked = display.isLocked, mode = display.mode.wire,
        qualityCap = display.qualityCap, rotation = display.rotation.quarterTurns,
        virtual = display.virtual, forced = forced,
        scheduledStartEpochMillis = display.scheduledStart?.toEpochMilliseconds() ?: 0,
        scheduledAction = display.scheduledAction?.wire ?: -1, positionNanos = display.seekPositionNanos,
        depth = display.depth,
        conforming = DisplayCapabilityPolicy.conformingFor(display.conforming, supportsConforming),
        shipId = display.shipId,
    )

    /** Unknown or legacy peers receive a flat representation until they advertise field 29. */
    private fun supportsConforming(player: ServerPlayer): Boolean =
        V2PlayerTracker.helloOf(player.uuid)?.supportsConforming == true

    fun sendSync(players: List<ServerPlayer>, syncData: SyncData) {
        val id = syncData.id ?: return
        VanillaNetworking.adapter.sendV2(players, DisplaySync(
            id = id, isSync = syncData.isSync, isPaused = !syncData.currentState,
            currentTimeMs = syncData.currentTime, durationMs = syncData.limitTime,
        ))
    }

    fun sendDelete(players: List<ServerPlayer>, id: UUID) =
        VanillaNetworking.adapter.sendV2(players, DisplayDelete(id))

    fun sendDisplayEnabled(player: ServerPlayer, isEnabled: Boolean) =
        VanillaNetworking.adapter.sendV2(listOf(player), SetDisplaysEnabled(isEnabled))

    fun sendClearCache(players: List<ServerPlayer>, uuids: List<UUID>) {
        if (uuids.isNotEmpty()) VanillaNetworking.adapter.sendV2(players, ClearCache(uuids))
    }

    private fun directionToFacingUtil(direction: net.minecraft.core.Direction): FacingUtil = when (direction) {
        Direction.NORTH -> FacingUtil.NORTH
        Direction.EAST -> FacingUtil.EAST
        Direction.SOUTH -> FacingUtil.SOUTH
        Direction.WEST -> FacingUtil.WEST
        Direction.UP -> FacingUtil.UP
        Direction.DOWN -> FacingUtil.DOWN
    }
}

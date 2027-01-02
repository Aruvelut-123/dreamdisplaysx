package com.dreamdisplaysx.platform.server.playback

import com.dreamdisplaysx.api.playback.model.DisplayPlaylist
import com.dreamdisplaysx.core.protocol.common.packets.DreamPacket
import com.dreamdisplaysx.platform.server.PaperServer
import com.dreamdisplaysx.platform.server.datatypes.display.DisplayData
import com.dreamdisplaysx.platform.server.datatypes.display.PaperDisplayData
import com.dreamdisplaysx.platform.server.managers.DisplayManager
import com.dreamdisplaysx.platform.server.playback.TimelineManager
import com.dreamdisplaysx.platform.server.meta.Scheduler
import com.dreamdisplaysx.platform.server.utils.PlatformUtil
import com.dreamdisplaysx.platform.server.utils.WorldGuardRegions
import com.dreamdisplaysx.platform.server.utils.net.PaperV2Networking
import io.github.arnodoelinger.platformweaver.PaperOnly
import org.jspecify.annotations.NullMarked
import java.util.*

/** `Paper` implementation of [PlaybackTransport]: v2 envelopes via [PaperV2Networking]. */
@PaperOnly
@NullMarked
object PaperPlaybackTransport : PlaybackTransport {
    /** Returns the current time in milliseconds. */
    override fun nowMs(): Long = System.currentTimeMillis()

    /** Broadcasts [packet] to all v2 players in [display]'s receivers. */
    override fun broadcast(display: DisplayData, packet: DreamPacket) {
        val paper = display as? PaperDisplayData ?: return
        if (PlatformUtil.isFolia) {
            DisplayManager.sendV2ToTrackedNearbyPlayers(paper, packet)
            return
        }
        val receivers = DisplayManager.getReceivers(paper)
        if (receivers.isNotEmpty()) PaperV2Networking.send(receivers, packet)
    }

    /** Sends [packet] to a single player with [playerId]. */
    override fun sendTo(playerId: UUID, packet: DreamPacket) {
        if (PlatformUtil.isFolia) {
            Scheduler.runTrackedPlayer(playerId) { player ->
                PaperV2Networking.send(listOf(player), packet)
            }
            return
        }
        val player = PaperServer.getInstance().server.getPlayer(playerId) ?: return
        PaperV2Networking.send(listOf(player), packet)
    }

    /** UUIDs of players currently in range of [display] (watch-party nearby / ready-check denominator). */
    override fun nearbyPlayerIds(display: DisplayData): List<UUID> {
        val paper = display as? PaperDisplayData ?: return emptyList()
        if (PlatformUtil.isFolia) return DisplayManager.getTrackedNearbyPlayerIds(paper)
        return DisplayManager.getReceivers(paper).map { it.uniqueId }
    }

    /** Display name for [playerId], or null if unknown / offline. */
    override fun playerName(playerId: UUID): String? {
        if (PlatformUtil.isFolia) return Scheduler.trackedPlayerName(playerId)
        return PaperServer.getInstance().server.getPlayer(playerId)?.name
    }

    /** True if [playerId] is recognized as an admin (op / delete permission). */
    override fun isAdmin(playerId: UUID): Boolean {
        if (PlatformUtil.isFolia) return Scheduler.trackedPlayerIsAdmin(playerId)
        return PaperServer.getInstance().server.getPlayer(playerId)
            ?.hasPermission(PaperServer.config.permissions.deleteOthers) == true
    }

    /** True if [playerId] is a member (or owner) of the `WorldGuard` region [display] stands in. */
    override fun isTerritoryMember(display: DisplayData, playerId: UUID): Boolean {
        val paper = display as? PaperDisplayData ?: return false
        val player = PaperServer.getInstance().server.getPlayer(playerId) ?: return false
        return WorldGuardRegions.isRegionMember(player, paper.pos1)
    }

    /** UUIDs of every online player. */
    override fun onlinePlayerIds(): List<UUID> = PaperServer.getInstance().server.onlinePlayers.map { it.uniqueId }

    /** Squared distance from [playerId] to (`x`, `y`, `z`) in [world], or null when offline or in a different world. */
    override fun playerDistanceSq(playerId: UUID, world: String, x: Double, y: Double, z: Double): Double? {
        val loc = PaperServer.getInstance().server.getPlayer(playerId)?.location ?: return null
        if (loc.world?.name != world) return null
        val dx = loc.x - x
        val dy = loc.y - y
        val dz = loc.z - z
        return dx * dx + dy * dy + dz * dz
    }

    /** Sends [display]'s `DisplayInfo` to one [playerId], regardless of render distance. */
    override fun sendDisplayInfo(playerId: UUID, display: DisplayData, forced: Boolean) {
        val paper = display as? PaperDisplayData ?: return
        val player = PaperServer.getInstance().server.getPlayer(playerId) ?: return
        DisplayManager.sendUpdate(paper, listOf(player), forced)
    }

    /** Runs [task] on the main / global region thread. */
    override fun runOnMainThread(task: () -> Unit) {
        Scheduler.runSync(task)
    }

    /** Persists [display] via the `Paper` storage backend. */
    override fun saveDisplay(display: DisplayData) {
        val paper = display as? PaperDisplayData ?: return
        Scheduler.runAsync { PaperServer.getInstance().storage.saveDisplay(paper) }
    }

    /** Applies [display]'s current URL / lang as a fresh video change (DisplayInfo + clock reset). */
    override fun notifyVideoChanged(display: DisplayData) {
        val paper = display as? PaperDisplayData ?: return
        val receivers = DisplayManager.getReceivers(paper)
        // TimelineManager is the sole authoritative clock for protocol-v2/v3 clients. Reset it
        // before publishing DisplayInfo, then publish the fresh timeline after the URL update.
        TimelineManager.resetVideo(paper)
        DisplayManager.sendUpdate(paper, receivers)
        TimelineManager.broadcastCurrent(paper)
    }

    /** Loads every persisted playlist via the `Paper` storage backend. */
    override fun loadAllPlaylists(): List<DisplayPlaylist> = PaperServer.getInstance().storage.loadAllPlaylists()

    /** Upserts [playlist] via the `Paper` storage backend. */
    override fun savePlaylist(playlist: DisplayPlaylist) {
        PaperServer.getInstance().storage.savePlaylist(playlist)
    }

    /** Removes [displayId]'s playlist rows via the `Paper` storage backend. */
    override fun deletePlaylist(displayId: UUID) {
        PaperServer.getInstance().storage.deletePlaylist(displayId)
    }

    /** Builds a synthetic 1x1 [PaperDisplayData] at the origin of the first loaded world. */
    override fun createVirtualDisplay(id: UUID, ownerId: UUID): DisplayData? {
        val world = PaperServer.getInstance().server.worlds.firstOrNull() ?: return null
        val loc = org.bukkit.Location(world, 0.0, 0.0, 0.0)
        return PaperDisplayData(id, ownerId, loc, loc, 1, 1, virtual = true)
    }
}

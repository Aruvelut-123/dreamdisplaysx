package com.dreamdisplaysx.platform.client.managers

import com.dreamdisplaysx.util.log.DreamLog
import com.dreamdisplaysx.api.display.model.property.DisplayId
import com.dreamdisplaysx.api.display.service.DisplaySystem
import com.dreamdisplaysx.api.runtime.registry.service.getOrNull
import com.dreamdisplaysx.core.protocol.common.packets.*
import com.dreamdisplaysx.core.services.DisplayStorage
import com.dreamdisplaysx.media.source.bilibili.BilibiliApi
import com.dreamdisplaysx.platform.client.Mod
import com.dreamdisplaysx.platform.client.capabilities.CapabilityNegotiationService
import com.dreamdisplaysx.platform.client.core.DreamServices
import com.dreamdisplaysx.platform.client.displays.DisplayRegistry
import com.dreamdisplaysx.platform.client.storage.ClientSettingsStore
import com.dreamdisplaysx.platform.client.ui.widgets.BilibiliAccountLabel
//? if >=1.20.5 {
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
//?} else
/*import com.dreamdisplaysx.platform.client.net.compat.CustomPacketPayload*/

/**
 * Single client-side dispatcher for incoming [DreamPacket]s (v2 and legacy-lifted alike) and the
 * raw payload sender bound to the platform [Mod] implementation.
 */
object ClientPacketManager {
    /** Logger. */
    private val logger = DreamLog.of("ClientPacketManager")

    /** The platform [Mod] used to send raw payloads; set via [bind]. */
    private lateinit var mod: Mod

    /** The latest applied [ServerHello]; legacy per-flag packets merge into this snapshot. */
    @Volatile
    var serverSnapshot: ServerHello = ServerHello(); private set

    /** Binds the platform [Mod] used to send packets. */
    fun bind(mod: Mod) {
        this.mod = mod
    }

    /** Sends a raw payload through the platform networking implementation. */
    fun send(packet: CustomPacketPayload) {
        mod.sendPacket(packet)
    }

    /** Applies an incoming packet to the client state; non-client-bound packets are ignored. */
    fun handle(packet: DreamPacket) {
        when (packet) {
            is ServerHello -> applyServerHello(packet)
            is SetDisplaysEnabled -> applyDisplaysEnabled(packet.enabled)
            is DisplayInfo -> DisplayLifecycleManager.handleInfoPacket(packet)
            is DisplaySync -> DisplayRegistry.screens[packet.id]?.let {
                it.updateData(packet)
                DisplayRegistry.recordScreen(it)
            }

            is SameContentState -> applySameContent(packet)
            is WatchPartyState -> DisplayRegistry.screens[packet.id]?.let {
                it.updateWatchParty(packet)
                DisplayRegistry.recordScreen(it)
            }

            is FullscreenState -> FullscreenController.handle(packet)
            is PlaylistState -> {
                val previous = PlaylistStateStore.stateOf(packet.displayId)
                // An idle / empty / all-pending queue is still a valid server snapshot. Keep it in
                // the mirror so the panel can show policy, mode, and pending rows until the display
                // is explicitly deleted or the connection is reset.
                PlaylistStateStore.apply(packet)
                if (previous != null && packet.playRevision > previous.playRevision) {
                    val item = packet.items.getOrNull(packet.currentIndex)
                    val previousItem = previous.items.getOrNull(previous.currentIndex)
                    // A URL change already arrives through DisplayInfo. Force a fresh generation
                    // when the selected item is the same media, which DisplayInfo deliberately
                    // de-duplicates. The previous item may be absent when an idle queue starts
                    // after CLEAR, so compare against the screen as the final source of truth.
                    val screen = DisplayRegistry.screens[packet.displayId]
                    if (item != null && screen != null &&
                        screen.videoUrl == item.url && screen.lang == item.lang &&
                        (previousItem == null || (previousItem.url == item.url && previousItem.lang == item.lang))
                    ) {
                        screen.replayPlaylistItem(item.url, item.lang)
                    }
                }
            }
            is RemotePlaybackToggle -> DisplayRegistry.screens[packet.id]?.setPaused(packet.paused)
            is RemoteControlOpen -> DisplayRegistry.screens[packet.displayId]?.let { screen ->
                com.dreamdisplaysx.platform.client.ui.DisplayMenu.open(screen)
            } ?: logger.warn("Remote control target {} is not loaded.", packet.displayId)
            is PlatformCredentials -> {
                ClientStateManager.bilibiliSessdata = packet.bilibiliSessdata
                BilibiliApi.cookie = packet.bilibiliSessdata
                BilibiliAccountLabel.invalidate()
                if (packet.bilibiliRefreshToken.isNotEmpty()) {
                    com.dreamdisplaysx.media.source.bilibili.BilibiliAuth.refreshToken = packet.bilibiliRefreshToken
                }
                if (packet.bilibiliSessdata.isNotEmpty()) {
                    logger.info("Received Bilibili login credential from the server.")
                    // Refresh quality on all active displays — login may unlock higher-quality streams.
                    DisplayRegistry.screens.values.forEach { it.reloadQuality() }
                }
            }
            is DisplayDelete -> handleDelete(packet)
            is ClearCache -> handleClearCache(packet)
            else -> logger.debug("Ignoring non-client-bound packet {}.", packet::class.simpleName)
        }
    }

    /** Applies one shared-content snapshot to every addressed display. */
    private fun applySameContent(packet: SameContentState) {
        packet.displayIds.forEach { id ->
            DisplayRegistry.screens[id]?.let { screen ->
                if (screen.videoUrl != packet.url) screen.loadVideo(packet.url, packet.lang)
                screen.updateData(DisplaySync(id, isSync = true, isPaused = packet.paused,
                    currentTimeMs = packet.positionMs, durationMs = packet.durationMs,
                    serverTimeMs = packet.serverTimeMs, loop = packet.loop, mode = packet.mode))
            }
        }
    }

    /** Replaces the capability snapshot wholesale and mirrors the flags into the client state. */
    private fun applyServerHello(packet: ServerHello) {
        serverSnapshot = packet
        ClientStateManager.isPremium = packet.isPremium
        ClientStateManager.isAdmin = packet.isAdmin
        ClientStateManager.isReportingEnabled = packet.isReportingEnabled
        DreamServices.registry.getOrNull<CapabilityNegotiationService>()
            ?.onServerCapabilities(packet)
    }

    /** Server-forced display toggle (admin command), persisted like the legacy channel did. */
    private fun applyDisplaysEnabled(enabled: Boolean) {
        ClientStateManager.displaysEnabled = enabled
        ClientStateManager.config.displaysEnabled = enabled
        ClientStateManager.config.save()
    }

    /** Removes a deleted display from the registry and erases its saved data (including seek position). */
    private fun handleDelete(packet: DisplayDelete) {
        DisplayRegistry.screens[packet.id]?.let { DisplayRegistry.unregisterScreen(it) }
        DisplayRegistry.unloadedScreens.remove(packet.id)
        DisplayStorage.removeDisplay(packet.id)
        ClientSettingsStore.remove(packet.id)
        PlaylistStateStore.remove(packet.id)
        logger.info("Display deleted and removed from saved data: ${packet.id}.")
    }

    private fun handleClearCache(packet: ClearCache) {
        packet.ids.forEach { uuid ->
            DisplayRegistry.screens[uuid]?.let { DisplayRegistry.unregisterScreen(it) }
            DisplayRegistry.unloadedScreens.remove(uuid)
            DreamServices.registry.getOrNull<DisplaySystem>()?.removeDisplay(DisplayId(uuid))
            DisplayStorage.removeDisplay(uuid)
            ClientSettingsStore.remove(uuid)
            PlaylistStateStore.remove(uuid)
        }
    }

    /** Resets per-server negotiation state on disconnect. */
    fun reset() {
        serverSnapshot = ServerHello()
        PlaylistStateStore.clear()
        FullscreenController.reset()
    }
}

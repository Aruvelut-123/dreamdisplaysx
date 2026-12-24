package com.dreamdisplaysx.platform.client.displays

import com.dreamdisplaysx.util.log.DreamLog
import com.dreamdisplaysx.api.display.event.DisplayEvent
import com.dreamdisplaysx.api.display.model.property.DisplayId
import com.dreamdisplaysx.api.display.service.DisplaySystem
import com.dreamdisplaysx.api.media.model.VideoQuality
import com.dreamdisplaysx.api.media.audio.service.keys.AudioAcousticsServices
import com.dreamdisplaysx.api.runtime.registry.service.getOrNull
import com.dreamdisplaysx.api.storage.model.FullDisplayData
import com.dreamdisplaysx.core.services.DisplayStorage
import com.dreamdisplaysx.platform.client.core.DreamServices
import com.dreamdisplaysx.platform.client.render.ConformingWorldMesh
import com.dreamdisplaysx.platform.client.render.StructureClientCompat
import com.dreamdisplaysx.platform.client.storage.ClientSettingsStore
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Central registry of all live [DisplayScreen]s and the event bus for their lifecycle changes. */
object DisplayRegistry {
    private val logger = DreamLog.of("DisplayRegistry")

    /** Screens registered by the application. */
    val screens = ConcurrentHashMap<UUID, DisplayScreen>()

    /** Screens unregistered by the application, but still in memory. */
    val unloadedScreens = ConcurrentHashMap<UUID, FullDisplayData>()

    /** Event listeners subscribed to display lifecycle events. */
    private val eventListeners = CopyOnWriteArrayList<(DisplayEvent) -> Unit>()

    /** The display system, if available. */
    private val displaySystem: DisplaySystem? get() = DreamServices.registry.getOrNull<DisplaySystem>()

    /** Returns a snapshot of all currently registered screens. */
    fun getScreens(): Collection<DisplayScreen> = screens.values

    /** Snapshot of screens currently parked fully warm, used by the adaptive warm-park budget. */
    fun dormantScreens(): List<DisplayScreen> = screens.values.filter { it.isDormant }

    /** Dispatches [event] to all registered listeners. */
    fun emit(event: DisplayEvent) {
        displaySystem?.publish(event) ?: eventListeners.forEach { it(event) }
    }

    /** Publishes the current screen snapshot into the application display system. */
    fun recordScreen(displayScreen: DisplayScreen) {
        if (!screens.containsKey(displayScreen.uuid)) return
        displaySystem?.recordDisplay(displayScreen.toDisplay())
    }

    /** Registers a new display screen. */
    fun registerScreen(displayScreen: DisplayScreen) {
        screens[displayScreen.uuid]?.unregister()

        val clientSettings = ClientSettingsStore.getSettings(
            displayScreen.uuid,
            DisplayScreen.defaultVolume(),
        )
        displayScreen.volume = clientSettings.volume
        displayScreen.quality = VideoQuality.parse(clientSettings.quality)
        displayScreen.muted = clientSettings.muted
        displayScreen.acousticsEnabled = clientSettings.acousticsEnabled
        displayScreen.danmakuEnabled = clientSettings.danmakuEnabled
        // Disk-persisted fallback (survives a full game restart); overridden below by the
        // same-session cache when present, which is fresher.
        displayScreen.savedTimeNanos = clientSettings.savedTimeNanos
        // Render distance follows the client's own chunk render distance on this fork.
        // The upstream persisted render-distance assignment is intentionally not applied.
        DisplayStorage.getDisplayData(displayScreen.uuid)?.let { saved ->
            displayScreen.savedTimeNanos = saved.currentTimeNanos
        }

        screens[displayScreen.uuid] = displayScreen
        recordScreen(displayScreen)
        DreamServices.registry.getOrNull(AudioAcousticsServices.ACOUSTICS)?.registerSource(displayScreen.uuid)
    }

    /** Unregisters a display; caches world-anchored ones for distance-triggered re-load. */
    fun unregisterScreen(displayScreen: DisplayScreen) {
        if (displayScreen.virtual) {
            ClientSettingsStore.remove(displayScreen.uuid)
        } else {
            unloadedScreens[displayScreen.uuid] = displayScreen.toFullDisplayData()
            ClientSettingsStore.setSavedTimeNanos(displayScreen.uuid, displayScreen.currentTimeNanos)
        }
        screens.remove(displayScreen.uuid)
        displayScreen.unregister()
        displaySystem?.removeDisplay(DisplayId(displayScreen.uuid))
        DreamServices.registry.getOrNull(AudioAcousticsServices.ACOUSTICS)?.unregisterSource(displayScreen.uuid)
        ConformingWorldMesh.forget(displayScreen.uuid)
    }

    /** Unregisters all display screens. */
    fun unloadAll() {
        val acoustics = DreamServices.registry.getOrNull(AudioAcousticsServices.ACOUSTICS)
        screens.values.forEach { it.unregister(); acoustics?.unregisterSource(it.uuid) }
        screens.keys.forEach { ConformingWorldMesh.forget(it) }
        screens.clear()
        unloadedScreens.clear()
        awaitingReconfirm.clear()
        displaySystem?.clearDisplays()
        // Structure ids are per-world: a transform sampled in the world we just left could place a
        // display against a hull that does not exist in the next one. The facade owns the single
        // cache both bridges share, so one call is enough whichever mod is installed.
        StructureClientCompat.invalidateTransforms()
    }

    /**
     * Stops every display's native player synchronously. SHUTDOWN ONLY: normal unloading uses the
     * async teardown so the client tick thread is never blocked, but that async work can be dropped
     * once the client executors are shut down — which left a display's libvlc audio player running
     * (audible) after the world was closed.
     */
    fun stopAllMediaBlocking() {
        screens.values.forEach { runCatching { it.stopMediaBlocking() } }
    }

    /** How long a carried-over display waits to be re-announced by the new server before it is dropped. */
    private const val RECONFIRM_GRACE_MS = 12_000L

    /** Display id -> instant after which an unconfirmed carry-over is torn down. */
    private val awaitingReconfirm = ConcurrentHashMap<UUID, Long>()

    /**
     * Level-change teardown: world-anchored displays go immediately, popout-active ones held for reconfirm grace.
     * [newBackend] (a proxy moved the player to another server) also forgets the distance-restore cache, whose
     * entries belong to the previous server and would otherwise reappear at the same coordinates on this one.
     */
    fun unloadAllForServerSwitch(newBackend: Boolean) {
        val now = System.currentTimeMillis()
        val carried = mutableSetOf<UUID>()
        for (screen in screens.values.toList()) {
            if (screen.isPopoutActive) {
                carried += screen.uuid
                awaitingReconfirm[screen.uuid] = now + RECONFIRM_GRACE_MS
            } else {
                // Per-display removal, never displaySystem.clearDisplays(): that one wipes every
                // display it knows about, and the removal event closes the very popout being carried.
                unregisterScreen(screen)
            }
        }
        // The distance cache belongs to the world we just left, whatever [newBackend] says.
        // `newBackend` compares `Minecraft.connection` identities and is false on the common path
        // "quit to title (ClientTickManager nulls lastConnection), then open another save": the
        // previous saves' parked displays then survived the switch, and the restore census only
        // checks the dimension key (`minecraft:overworld` in every save) plus distance — so a save
        // that happens to store a display near the same coordinates had that display recreated,
        // native players and audio included. Keep only the popout-reconfirm carry-overs.
        unloadedScreens.keys.retainAll(carried)
        awaitingReconfirm.keys.retainAll(carried)
    }

    /** The new server re-announced [displayId]; it is no longer provisional. */
    fun markReconfirmed(displayId: UUID) {
        awaitingReconfirm.remove(displayId)
    }

    /** Drops carried-over displays the new server never re-announced. Called once per client tick. */
    fun tickReconfirm() {
        if (awaitingReconfirm.isEmpty()) return
        val now = System.currentTimeMillis()
        for ((displayId, deadline) in awaitingReconfirm.entries.toList()) {
            if (deadline > now) continue
            awaitingReconfirm.remove(displayId)
            screens[displayId]?.let { unregisterScreen(it) }
        }
    }

    /**
     * Drops every distance-cached display that belongs to a world we are no longer in.
     *
     * [unloadedScreens] is a *render-distance* cache, not a cross-world carry-over: entries park a
     * display because the player walked away from it. A JOIN recycles that map by mistake when the
     * disconnect teardown has not run yet (DISCONNECT is posted to the client thread, and a quick
     * "quit to title, open another save" can join before it drains), and the restore census
     * ([DisplayLifecycleManager.restoreVisibleUnloadedScreens]) then only checks the dimension key —
     * which is `minecraft:overworld` in *every* save — plus distance. Two worlds that both store
     * displays near the same coordinates therefore resurrect each other's screens, native players
     * included, which is what produced "world A's sound plays inside world B".
     *
     * The live [screens] map is intentionally untouched: screens that legitimately survived the
     * switch (a proxy hand-off, a carried popout) are reconciled by [unloadAllForServerSwitch] and
     * the reconfirm grace window, not here.
     */
    fun discardUnloadedScreensForJoin(serverId: String) {
        if (unloadedScreens.isEmpty()) return
        val dropped = unloadedScreens.size
        unloadedScreens.clear()
        awaitingReconfirm.clear()
        logger.info(
            "Discarded {} distance-cached display(s) carried into server '{}' from a previous world.",
            dropped, serverId,
        )
    }

    /** Saves the display screen data to disk. */
    fun saveScreenData(displayScreen: DisplayScreen) {
        DisplayStorage.saveDisplayData(displayScreen.uuid, displayScreen.toFullDisplayData())
        ClientSettingsStore.setSavedTimeNanos(displayScreen.uuid, displayScreen.currentTimeNanos)
    }

    /** Restores the display snapshot cached for [serverId] (e.g. saved timecodes) from a prior session. */
    fun loadScreensForServer(serverId: String) {
        DisplayStorage.load(serverId, DisplayStorage.snapshot(serverId))
    }

    /** Saves all display screens to disk. */
    fun saveAllScreens() {
        screens.values.forEach { saveScreenData(it) }
    }
}

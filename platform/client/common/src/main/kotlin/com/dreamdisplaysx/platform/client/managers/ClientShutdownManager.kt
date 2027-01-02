package com.dreamdisplaysx.platform.client.managers

import com.dreamdisplaysx.api.runtime.registry.service.getOrNull
import com.dreamdisplaysx.platform.client.Focuser
import com.dreamdisplaysx.platform.client.core.ClientApplication
import com.dreamdisplaysx.platform.client.core.DreamServices
import com.dreamdisplaysx.platform.client.displays.DisplayRegistry
import com.dreamdisplaysx.media.player.MediaPlayer
import com.dreamdisplaysx.util.DreamCoroutines

/**
 * Handles client shutdown cleanup.
 */
object ClientShutdownManager {
    /** Stops the application, saves and unloads screens, shuts down coroutines, and interrupts the focuser. */
    fun stop() {
        MediaPlayer.shutdownBackgroundWork()
        // Stop the native players synchronously BEFORE anything else can drop the async teardown: the
        // per-display stop queued by unregister() runs on executors that are shut down further below,
        // and a libvlc audio player left alive kept playing after the world was closed.
        DisplayRegistry.stopAllMediaBlocking()
        DreamServices.registry.getOrNull<ClientApplication>()?.stop()
        DisplayRegistry.saveAllScreens()
        ClientStartupManager.stop()
        DreamCoroutines.shutdown()
        DisplayRegistry.unloadAll()
        Focuser.instance?.interrupt()
    }
}

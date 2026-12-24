package com.dreamdisplaysx.platform.server.registrar

import com.dreamdisplaysx.platform.server.PaperServer
import com.dreamdisplaysx.platform.server.managers.DisplayManager
import com.dreamdisplaysx.platform.server.meta.Updater
import com.dreamdisplaysx.platform.server.playback.FullscreenBroadcastManager
import com.dreamdisplaysx.platform.server.playback.PlaylistManager
import com.dreamdisplaysx.platform.server.playback.TimelineManager
import com.dreamdisplaysx.platform.server.playback.WatchPartyManager
import com.dreamdisplaysx.platform.server.proxy.ProxyBridge
import com.dreamdisplaysx.platform.server.utils.PlatformUtil
import io.github.arnodoelinger.platformweaver.PaperOnly
import java.util.concurrent.TimeUnit

/**
 * Manages the registration of scheduled tasks.
 */
@PaperOnly
object SchedulerRegistrar {
    /** The interval between display updates in ticks. */
    private const val TICKS_PER_SECOND = 20L

    /** Tick delay in milliseconds. */
    private const val TICK_MILLIS = 50L

    /** The interval between update checks in ticks. */
    private const val DISPLAY_UPDATE_INTERVAL_TICKS = 1L * TICKS_PER_SECOND

    /** The interval between update checks in ticks. */
    private const val UPDATE_CHECK_INTERVAL_TICKS = 60L * 60L * TICKS_PER_SECOND

    /** Schedules the periodic display update tick and, when enabled, the hourly update check. */
    fun runRepeatingTasks(plugin: PaperServer) {
        runRepeatingSync(
            plugin,
            DISPLAY_UPDATE_INTERVAL_TICKS,
            DISPLAY_UPDATE_INTERVAL_TICKS
        ) {
            if (PlatformUtil.isFolia) {
                DisplayManager.updateAllDisplaysForTrackedPlayers()
            } else {
                DisplayManager.updateAllDisplays()
            }
            TimelineManager.tick()
            PlaylistManager.tick()
            WatchPartyManager.tick()
            FullscreenBroadcastManager.tick()
            ProxyBridge.tick()
        }
        val settings = PaperServer.config.settings
        if (settings.updatesEnabled) {
            runRepeatingAsync(
                plugin,
                TICKS_PER_SECOND,
                UPDATE_CHECK_INTERVAL_TICKS
            ) {
                Updater.checkForUpdates(
                    settings.repoOwner,
                    settings.repoName
                )
            }
        }
    }

    /** Schedules [task] on the `Paper` / `Folia` global tick scheduler. */
    private fun runRepeatingSync(plugin: PaperServer, delayTicks: Long, intervalTicks: Long, task: Runnable) {
        if (PlatformUtil.isFolia) {
            plugin.server.globalRegionScheduler.runAtFixedRate(
                plugin,
                { task.run() },
                delayTicks.coerceAtLeast(1L),
                intervalTicks.coerceAtLeast(1L),
            )
        } else {
            plugin.server.scheduler.runTaskTimer(plugin, task, delayTicks, intervalTicks)
        }
    }

    /** Schedules [task] on `Paper`'s async scheduler. */
    // The Paper async scheduler only exists from 1.20 (alongside Folia), so plain Paper uses the Bukkit one
    private fun runRepeatingAsync(plugin: PaperServer, delayTicks: Long, intervalTicks: Long, task: Runnable) {
        if (PlatformUtil.isFolia) {
            plugin.server.asyncScheduler.runAtFixedRate(
                plugin,
                { task.run() },
                delayTicks.coerceAtLeast(0L) * TICK_MILLIS,
                intervalTicks.coerceAtLeast(1L) * TICK_MILLIS,
                TimeUnit.MILLISECONDS,
            )
        } else {
            plugin.server.scheduler.runTaskTimerAsynchronously(plugin, task, delayTicks.coerceAtLeast(0L), intervalTicks.coerceAtLeast(1L))
        }
    }
}

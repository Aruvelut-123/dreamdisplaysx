package com.dreamdisplaysx.platform.client.debug

import com.dreamdisplaysx.media.player.util.LibVlcNativesLoader
import com.dreamdisplaysx.platform.client.displays.DisplayRegistry
import com.dreamdisplaysx.util.GeneralUtil
import net.minecraft.client.resources.language.I18n
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Collects runtime debug information for the F3 debug overlay.
 * Thread-safe; called from the render thread (or any thread via [getLines]).
 */
object DebugStats {
    /** Cached LibVLC version string, read once (populated by [LibVlcNativesLoader]). */
    val libvlcVersion: String
        get() = LibVlcNativesLoader.libvlcVersion ?: "unavailable"

    /** FFmpeg runtime version, or `"unavailable"` when the FFmpeg pipeline has not been installed. */
    val ffmpegVersion: String
        get() = com.dreamdisplaysx.media.player.MediaPlayer.ffmpegRuntimeVersion ?: "unavailable"

    /** Cached mod version. */
    val modVersion: String by lazy { GeneralUtil.getPrettyModVersion() }

    /** Cached git commit id. */
    val commitId: String by lazy { I18n.get("dreamdisplaysx.debug.commit") }

    /** Whether a NeoForge-native entry is already registered (to avoid double-adding in mixin). */
    val neoForgeEntryRegistered = AtomicBoolean(false)

    /**
     * Returns the current debug lines to display on the F3 overlay.
     * Safe to call from any thread.
     */
    fun getLines(): List<String> = buildList {
        add("§bDream DisplaysX §a$modVersion")
        add("§7Commit: §f$commitId")
        add("§7LibVLC: §f$libvlcVersion")
        add("§7FFmpeg: §f$ffmpegVersion")
        val screenCount = runCatching { DisplayRegistry.getScreens().size }.getOrDefault(0)
        add("Displays: $screenCount active")
        if (screenCount > 0) {
            val playing = DisplayRegistry.getScreens().firstOrNull { it.isVideoStarted }
            if (playing != null) {
                add("Video FPS: %.1f".format(playing.videoFps))
                playing.streamInfo?.let { add("Stream: $it") }
                playing.frameIntervalInfo?.let { add("Frame int: $it") }
            }
        }
    }
}
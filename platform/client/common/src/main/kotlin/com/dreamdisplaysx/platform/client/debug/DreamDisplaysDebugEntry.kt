package com.dreamdisplaysx.platform.client.debug

//? if >=26 {
import com.dreamdisplaysx.util.GeneralUtil
import net.minecraft.client.resources.language.I18n
import net.minecraft.client.gui.components.debug.DebugEntryCategory
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer
import net.minecraft.client.gui.components.debug.DebugScreenEntries
import net.minecraft.client.gui.components.debug.DebugScreenEntry
import net.minecraft.resources.Identifier
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk

/**
 * 26.x native [DebugScreenEntry] that displays Dream DisplaysX runtime info
 * directly in the F3 debug overlay, using the official Minecraft debug entry API.
 * Uses [addToGroup] to place lines on the right side alongside system specs.
 */
object DreamDisplaysDebugEntry : DebugScreenEntry {
    private val libvlcVersion: String
        get() = com.dreamdisplaysx.media.player.util.LibVlcNativesLoader.libvlcVersion ?: "unavailable"

    private val ffmpegVersion: String
        get() = com.dreamdisplaysx.media.player.MediaPlayer.ffmpegRuntimeVersion ?: "unavailable"

    private val modVersion: String by lazy { GeneralUtil.getPrettyModVersion() }

    private val commitId: String by lazy { I18n.get("dreamdisplaysx.debug.commit") }

    /** Shared group for right-side display alongside system specs. */
    private val groupId = Identifier.fromNamespaceAndPath("minecraft", "system_specs")

    override fun display(
        displayer: DebugScreenDisplayer,
        level: Level?,
        clientChunk: LevelChunk?,
        serverChunk: LevelChunk?,
    ) {
        displayer.addToGroup(groupId, "§bDream DisplaysX §a$modVersion")
        displayer.addToGroup(groupId, "§7Commit: §f$commitId")
        displayer.addToGroup(groupId, "§7LibVLC: §f$libvlcVersion")
        displayer.addToGroup(groupId, "§7FFmpeg: §f$ffmpegVersion")
        val screenCount = runCatching {
            com.dreamdisplaysx.platform.client.displays.DisplayRegistry.getScreens().size
        }.getOrDefault(0)
        if (screenCount > 0) {
            val gpu = com.dreamdisplaysx.media.player.MediaPlayer.framesToGpu.get()
            val dropped = com.dreamdisplaysx.media.player.MediaPlayer.framesDropped.get()
            displayer.addToGroup(groupId, "Displays: $screenCount active")
            displayer.addToGroup(groupId, "Frames: $gpu GPU, $dropped dropped")
            // Delivered video FPS of the first playing screen (debug aid for slow-framerate reports).
            val playing = com.dreamdisplaysx.platform.client.displays.DisplayRegistry.getScreens()
                .firstOrNull { it.isVideoStarted }
            if (playing != null) {
                displayer.addToGroup(groupId, "Video FPS: %.1f".format(playing.videoFps))
                // Source stream identity: codec / resolution / source fps — tells whether a low
                // delivered FPS is a codec problem (AV1/HEVC soft-decode) rather than rendering.
                playing.streamInfo?.let { displayer.addToGroup(groupId, "Stream: $it") }
                // Frame interval min/avg/max (ms): min≈source-frame interval with avg≈2x ⇒ libvlc
                // is dropping half the frames (clock throttling); min≈avg≈slow ⇒ decoder-limited.
                playing.frameIntervalInfo?.let { displayer.addToGroup(groupId, "Frame int: $it") }
            }
        }
        val decoder = com.dreamdisplaysx.media.player.MediaPlayer.currentDecoder.get()
        displayer.addToGroup(groupId, "Decoder: $decoder")
    }

    override fun isAllowed(reducedDebug: Boolean): Boolean = true

    override fun category(): DebugEntryCategory = DebugEntryCategory.SCREEN_TEXT
}

/**
 * Registers [DreamDisplaysDebugEntry] into the F3 debug screen's entry map.
 * Safe to call from mod init (Minecraft classes are resolvable).
 */
object DebugScreenEntryRegistrar {
    private val DEBUG_ENTRY_ID = Identifier.fromNamespaceAndPath("dreamdisplaysx", "debug")

    fun register() {
        val field = DebugScreenEntries::class.java.getDeclaredField("ENTRIES_BY_ID")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val map = field.get(null) as MutableMap<Identifier, DebugScreenEntry>
        map[DEBUG_ENTRY_ID] = DreamDisplaysDebugEntry
    }
}
//?}
package com.dreamdisplaysx.platform.client.player.platform

import com.dreamdisplaysx.api.media.model.DreamMediaException
import com.dreamdisplaysx.api.media.model.VideoQuality
import com.dreamdisplaysx.api.media.player.PlaybackHost
import com.dreamdisplaysx.api.playback.model.PlaybackMode
import com.dreamdisplaysx.platform.client.displays.DisplayScreen
import net.minecraft.client.Minecraft
import java.util.*

/**
 * Adapts a Minecraft [DisplayScreen] to the platform-agnostic [PlaybackHost] the media player drives.
 * Keeps the player decoupled from the screen's full surface; all calls delegate to [screen].
 */
class DisplayPlaybackHost(private val screen: DisplayScreen) : PlaybackHost {
    /** The display's unique id. */
    override val uuid: UUID get() = screen.uuid

    /** The display's requested video quality. */
    override val quality: VideoQuality get() = screen.quality

    /** Current target texture width (pending texture during a quality handoff). */
    override val textureWidth: Int get() = screen.textureWidth

    /** Current target texture height (pending texture during a quality handoff). */
    override val textureHeight: Int get() = screen.textureHeight

    /** Whether playback is paused. */
    override val isPaused: Boolean get() = screen.isPaused

    /** The mode the player experiences (`WATCH_PARTY` while a session is live). */
    override val effectiveMode: PlaybackMode get() = screen.effectiveMode

    /** True only when a looping fullscreen overlay or a playlist-less wall display wants a replay. */
    override val shouldLoopOnEnd: Boolean get() = screen.shouldLoopOnEnd()

    /** Aspect ratio of the decoded content, surfaced for popout sizing. */
    override var videoContentAspect: Double
        get() = screen.videoContentAspect
        set(value) {
            screen.videoContentAspect = value
        }

    /** Pixel height of the decoded content, so the texture can be sized to match the source. */
    override var videoContentHeight: Int
        get() = screen.videoContentHeight
        set(value) { screen.videoContentHeight = value }

    /** Current display media generation; each MediaPlayer captures this when it is created. */
    override val playbackGeneration: Long get() = screen.mediaGeneration

    /** The display's current media error, or `null` when healthy. */
    override var mediaError: DreamMediaException?
        get() = screen.mediaError
        set(value) {
            screen.mediaError = value
        }

    /** Notifies the screen that a user seek to [positionNanos] completed (emits the intent upstream). */
    override fun afterSeek(positionNanos: Long) = screen.afterSeek(positionNanos)

    /** Stages a new-resolution texture for a quality switch. */
    override fun beginQualityHandoff() = screen.beginQualityHandoff()

    /** Drops a staged quality-handoff texture. */
    override fun cancelQualityHandoff() = screen.cancelQualityHandoff()

    /** Recreates the GPU texture (e.g. after a resolution change). */
    override fun reloadTexture() = screen.reloadTexture()

    /**
     * Marks playback as ended at [positionNanos], on the game thread.
     *
     * The call arrives from libvlc's event thread (or the media control executor). `onPlaybackEnded`
     * persists per-display settings and can close a fullscreen overlay, so it must not run there:
     * doing it on the control executor stalled every later start/stop queued behind it, which is what
     * made video switching appear dead until the display was reloaded.
     */
    override fun onPlaybackEnded(positionNanos: Long) {
        onPlaybackEnded(positionNanos, playbackGeneration)
    }

    override fun onPlaybackEnded(positionNanos: Long, playbackGeneration: Long) {
        Minecraft.getInstance().execute { screen.onPlaybackEnded(positionNanos, playbackGeneration) }
    }
}

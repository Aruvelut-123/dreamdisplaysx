package com.dreamdisplaysx.api.media.session.service

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.display.model.property.DisplayId
import com.dreamdisplaysx.api.media.session.event.MediaSessionEvent
import com.dreamdisplaysx.api.media.session.property.MediaSessionState
import com.dreamdisplaysx.api.media.source.model.MediaMetadata

/**
 * Live playback session for one display; owns decoder / player resources, closed by caller.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
interface MediaSessionService : AutoCloseable {
    /** Stable session id used to correlate events and display runtime state. */
    val sessionId: String

    /** Display this session belongs to. */
    val displayId: DisplayId

    /** Current lifecycle state of the media session. */
    val state: MediaSessionState

    /** Current playback position (ms) in the resolved media timeline. */
    val currentPositionMs: Long

    /** Total duration in milliseconds, or null for live / unknown-length media. */
    val durationMs: Long?

    /** Metadata resolved for the current media. */
    val metadata: MediaMetadata

    /** Requests playback to start or resume. */
    fun play()

    /** Requests playback to pause at the current position. */
    fun pause()

    /** Seeks to [positionMs] in the resolved media timeline. */
    fun seek(positionMs: Long)

    /** Sets the session volume multiplier. */
    fun setVolume(volume: Float)

    /** Subscribes [listener] to session events; close the returned handle to unsubscribe. */
    fun on(listener: (MediaSessionEvent) -> Unit): AutoCloseable
}

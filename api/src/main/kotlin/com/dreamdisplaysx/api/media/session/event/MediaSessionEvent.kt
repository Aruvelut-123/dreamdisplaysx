package com.dreamdisplaysx.api.media.session.event

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.media.model.DreamMediaException
import com.dreamdisplaysx.api.media.session.property.MediaSessionState
import com.dreamdisplaysx.api.media.source.model.MediaMetadata

/**
 * Events emitted by a [com.dreamdisplaysx.api.media.session.service.MediaSessionService] as its state, timeline, and metadata change.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
sealed interface MediaSessionEvent {
    /** The session changed from [previous] to [current]. */
    data class StateChanged(
        val previous: MediaSessionState,
        val current: MediaSessionState,
    ) : MediaSessionEvent

    /** Playback position advanced or was corrected to [positionMs]. */
    data class PositionChanged(val positionMs: Long) : MediaSessionEvent

    /** Playback failed with [cause]. Fatal errors usually move the session into [MediaSessionState.Error]. */
    data class Error(val cause: DreamMediaException) : MediaSessionEvent

    /** The media reached its natural end. */
    data object Ended : MediaSessionEvent

    /** Playback stalled because decode / network / buffering stopped producing frames. */
    data object Stalled : MediaSessionEvent

    /** Playback recovered after a previous [Stalled] event. */
    data object Recovered : MediaSessionEvent

    /** Rich metadata became available after session creation. */
    data class MetadataReady(val metadata: MediaMetadata) : MediaSessionEvent
}

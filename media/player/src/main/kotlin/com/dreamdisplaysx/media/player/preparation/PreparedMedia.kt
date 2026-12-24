package com.dreamdisplaysx.media.player.preparation

import com.dreamdisplaysx.api.media.source.model.SubtitleTrack
import com.dreamdisplaysx.media.player.stream.ActiveStreams

/**
 * Result returned by [MediaPreparationService.prepare] on success.
 * Contains everything needed to start playback.
 */
data class PreparedMedia(
    val streamSet: ActiveStreams,
    val isLive: Boolean,
    val isSeekable: Boolean,
    val durationNanos: Long,
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
)

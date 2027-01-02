package com.dreamdisplaysx.media.player.events

import com.dreamdisplaysx.api.media.model.DreamMediaException

/**
 * Callbacks emitted by `MediaPlayer` to decouple playback logic from the rendering / UI layer.
 * Lambdas are invoked from the control executor unless noted otherwise.
 */
internal data class PlayerEvents(
    /** Called on an unrecoverable playback error. */
    val onError: (DreamMediaException) -> Unit,

    /** Called after a seek with the requested target (nanos) so the screen can reset its overlay state. */
    val onSeek: (Long) -> Unit,
)

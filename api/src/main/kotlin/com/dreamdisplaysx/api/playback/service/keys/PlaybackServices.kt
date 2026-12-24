package com.dreamdisplaysx.api.playback.service.keys

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.playback.service.PlaybackService
import com.dreamdisplaysx.api.runtime.registry.model.ServiceKey

/**
 * Playback service keys.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
object PlaybackServices {
    /** Public display playback command surface. */
    val PLAYBACK: ServiceKey<PlaybackService> =
        ServiceKey("dreamdisplaysx:playback", PlaybackService::class.java)
}

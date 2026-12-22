package com.dreamdisplaysx.api.media.audio.service.keys

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.media.audio.service.AudioAcousticsService
import com.dreamdisplaysx.api.runtime.registry.model.ServiceKey

/**
 * Acoustics service keys.
 *
 * @since 1.9.x
 */
@DreamDisplaysXUnstableApi
object AudioAcousticsServices {
    /** The single acoustics engine instance for the client. */
    val ACOUSTICS: ServiceKey<AudioAcousticsService> =
        ServiceKey("dreamdisplaysx:audio_acoustics", AudioAcousticsService::class.java)
}

package com.dreamdisplaysx.api.platform.service.keys

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.platform.identity.Platform
import com.dreamdisplaysx.api.runtime.registry.model.ServiceKey

/**
 * Platform service keys.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
object PlatformServices {
    /** Platform service. */
    val PLATFORM: ServiceKey<Platform> =
        ServiceKey("dreamdisplaysx:platform", Platform::class.java)
}

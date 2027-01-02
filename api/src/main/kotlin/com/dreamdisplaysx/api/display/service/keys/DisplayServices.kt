package com.dreamdisplaysx.api.display.service.keys

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.display.service.DisplayService
import com.dreamdisplaysx.api.runtime.registry.model.ServiceKey

/**
 * Display service keys. Modules should prefer these keys over ad-hoc class lookups when depending on public display
 * services.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
object DisplayServices {
    /** Public display registry and command surface. */
    val DISPLAY: ServiceKey<DisplayService> =
        ServiceKey("dreamdisplaysx:display", DisplayService::class.java)
}

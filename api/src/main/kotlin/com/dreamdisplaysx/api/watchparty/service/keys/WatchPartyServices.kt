package com.dreamdisplaysx.api.watchparty.service.keys

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.runtime.registry.model.ServiceKey
import com.dreamdisplaysx.api.watchparty.service.WatchPartyService

/**
 * Watch party service keys.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
object WatchPartyServices {
    /** Public Watch party session command surface. */
    val WATCH_PARTY: ServiceKey<WatchPartyService> =
        ServiceKey("dreamdisplaysx:watch_party", WatchPartyService::class.java)
}

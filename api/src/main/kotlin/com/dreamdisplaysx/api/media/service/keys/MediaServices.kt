package com.dreamdisplaysx.api.media.service.keys

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.media.search.service.MediaSearchService
import com.dreamdisplaysx.api.media.source.service.MediaResolverRegistry
import com.dreamdisplaysx.api.runtime.registry.model.ServiceKey

/**
 * Media service keys.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
object MediaServices {
    /** Ordered resolver chain for media sources. */
    val RESOLVER_REGISTRY: ServiceKey<MediaResolverRegistry> =
        ServiceKey("dreamdisplaysx:media_resolver_registry", MediaResolverRegistry::class.java)

    /** Search and related-video lookup service. */
    val SEARCH: ServiceKey<MediaSearchService> =
        ServiceKey("dreamdisplaysx:media_search", MediaSearchService::class.java)
}

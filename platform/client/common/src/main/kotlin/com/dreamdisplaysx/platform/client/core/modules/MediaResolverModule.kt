package com.dreamdisplaysx.platform.client.core.modules

import com.dreamdisplaysx.api.media.service.keys.MediaServices
import com.dreamdisplaysx.api.media.stream.service.StreamSelector
import com.dreamdisplaysx.api.runtime.module.DreamDisplaysXModule
import com.dreamdisplaysx.api.runtime.module.ModuleContext
import com.dreamdisplaysx.api.runtime.registry.service.register
import com.dreamdisplaysx.media.source.DefaultMediaResolverProvider
import com.dreamdisplaysx.media.source.DefaultMediaResolverRegistry
import com.dreamdisplaysx.media.source.DefaultStreamSelector
import com.dreamdisplaysx.media.source.DirectSearchService

/** Installs the media resolver chain, search service, and stream selector. */
object MediaResolverModule : DreamDisplaysXModule {
    /** Media resolver module. */
    override val id: String = "dreamdisplaysx:media_resolver"

    /** Installs the media resolver chain, search service, and stream selector. */
    override fun install(context: ModuleContext) {
        val resolverChain = DefaultMediaResolverRegistry().apply {
            DefaultMediaResolverProvider.resolvers().forEach(::register)
        }

        val services = context.services
        services.register(MediaServices.RESOLVER_REGISTRY, resolverChain)
        services.register(MediaServices.SEARCH, DirectSearchService)
        services.register<StreamSelector>(DefaultStreamSelector())
    }
}

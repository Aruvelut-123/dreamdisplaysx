package com.dreamdisplaysx.platform.client.core

import com.dreamdisplaysx.api.platform.identity.Platform
import com.dreamdisplaysx.api.runtime.registry.service.ServiceRegistry
import com.dreamdisplaysx.platform.client.managers.ClientStateManager

/**
 * Default [ClientContext]: the process-wide [DreamServices.registry] and [ClientStateManager],
 * bound to the loader-specific [Platform] the entrypoint registered.
 */
class DefaultClientContext(override val platform: Platform) : ClientContext {
    /** The [ClientMutableState] instance for this context. */
    override val state: ClientMutableState = ClientStateManager

    /** The [ServiceRegistry] instance for this context. */
    override val services: ServiceRegistry = DreamServices.registry
}

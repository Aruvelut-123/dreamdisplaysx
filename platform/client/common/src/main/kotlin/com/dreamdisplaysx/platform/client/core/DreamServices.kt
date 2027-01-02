package com.dreamdisplaysx.platform.client.core

import com.dreamdisplaysx.api.runtime.registry.service.ServiceRegistry
import com.dreamdisplaysx.core.runtime.DefaultServiceRegistry

/**
 * Process-wide [ServiceRegistry] holder.
 */
object DreamServices {
    /** The shared registry. Services are populated once the client application installs its modules. */
    val registry: ServiceRegistry = DefaultServiceRegistry()
}

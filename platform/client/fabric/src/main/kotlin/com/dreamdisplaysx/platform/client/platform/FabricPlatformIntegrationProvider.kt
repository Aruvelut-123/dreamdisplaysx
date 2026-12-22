package com.dreamdisplaysx.platform.client.platform

import com.dreamdisplaysx.api.platform.identity.Platform
import com.dreamdisplaysx.api.platform.service.PlatformIntegrationService

/** Supplies the `Fabric` [Platform] adapter. */
object FabricPlatformIntegrationProvider : PlatformIntegrationService {
    override fun create(): Platform = FabricPlatform
}

package com.dreamdisplaysx.platform.client.platform

import com.dreamdisplaysx.api.platform.identity.Platform
import com.dreamdisplaysx.api.platform.service.PlatformIntegrationService

/** Supplies the `NeoForge` [Platform] adapter. */
object NeoForgePlatformIntegrationProvider : PlatformIntegrationService {
    override fun create(): Platform = NeoForgePlatform
}

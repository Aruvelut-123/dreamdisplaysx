package com.dreamdisplaysx.api.platform.service

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.platform.identity.Platform

/**
 * Supplies the [Platform] adapter.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
fun interface PlatformIntegrationService {
    /** Creates the platform adapter instance. */
    fun create(): Platform
}

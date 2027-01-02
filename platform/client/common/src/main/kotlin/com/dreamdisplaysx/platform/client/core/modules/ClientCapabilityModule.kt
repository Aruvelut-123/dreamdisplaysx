package com.dreamdisplaysx.platform.client.core.modules

import com.dreamdisplaysx.api.runtime.module.DreamDisplaysXModule
import com.dreamdisplaysx.api.runtime.module.ModuleContext
import com.dreamdisplaysx.api.runtime.registry.service.register
import com.dreamdisplaysx.platform.client.capabilities.CapabilityNegotiationService
import com.dreamdisplaysx.platform.client.capabilities.ClientCapabilityDetector
import com.dreamdisplaysx.platform.client.capabilities.DefaultCapabilityNegotiationService
import com.dreamdisplaysx.platform.client.capabilities.MinecraftClientCapabilityDetector

/** Installs local capability detection and server capability negotiation services. */
object ClientCapabilityModule : DreamDisplaysXModule {
    /** The ID of this module. */
    override val id: String = "dreamdisplaysx:client_capability"

    /** Installs the capability detector and negotiation service. */
    override fun install(context: ModuleContext) {
        val detector = MinecraftClientCapabilityDetector
        val services = context.services
        services.register<ClientCapabilityDetector>(detector)
        services.register<CapabilityNegotiationService>(DefaultCapabilityNegotiationService(detector))
    }
}

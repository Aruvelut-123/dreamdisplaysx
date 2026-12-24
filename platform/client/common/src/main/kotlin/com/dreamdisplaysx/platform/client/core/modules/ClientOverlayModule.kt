package com.dreamdisplaysx.platform.client.core.modules

import com.dreamdisplaysx.api.runtime.module.DreamDisplaysXModule
import com.dreamdisplaysx.api.runtime.module.ModuleContext
import com.dreamdisplaysx.api.runtime.registry.service.register
import com.dreamdisplaysx.platform.client.managers.ClientStateManager
import com.dreamdisplaysx.platform.client.overlay.CrosshairPolicy
import com.dreamdisplaysx.platform.client.overlay.OverlayManager
import com.dreamdisplaysx.platform.client.popout.DefaultPopoutManager
import com.dreamdisplaysx.platform.client.popout.PopoutManager
import com.dreamdisplaysx.platform.client.ui.FullscreenOverlayManager
import com.dreamdisplaysx.platform.client.ui.PipOverlayManager

/** Installs overlay, crosshair, and popout services. */
object ClientOverlayModule : DreamDisplaysXModule {
    /** The ID of this module. */
    override val id: String = "dreamdisplaysx:client_overlay"

    /** Installs the overlay manager, crosshair policy, and popout manager. */
    override fun install(context: ModuleContext) {
        val services = context.services
        services.register<OverlayManager>(PipOverlayManager)
        services.register<CrosshairPolicy>(CrosshairPolicy {
            ClientStateManager.isOnScreen || FullscreenOverlayManager.isImmersiveActive
        })
        services.register<PopoutManager>(DefaultPopoutManager())
    }
}

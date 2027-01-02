package com.dreamdisplaysx.platform.client.core.modules

import com.dreamdisplaysx.api.display.service.*
import com.dreamdisplaysx.api.display.service.keys.DisplayServices
import com.dreamdisplaysx.api.playback.service.PlaybackPort
import com.dreamdisplaysx.api.runtime.module.DreamDisplaysXModule
import com.dreamdisplaysx.api.runtime.module.ModuleContext
import com.dreamdisplaysx.api.runtime.registry.service.register
import com.dreamdisplaysx.api.watchparty.service.WatchPartyPort
import com.dreamdisplaysx.core.services.DefaultDisplayService
import com.dreamdisplaysx.core.services.DefaultDisplaySystem
import com.dreamdisplaysx.platform.client.displays.MinecraftDisplayCommands

/** Installs the client-side display system and its public [DisplayService]. */
object CoreDisplayModule : DreamDisplaysXModule {
    /** The ID of this module. */
    override val id: String = "dreamdisplaysx:core_display"

    /** Installs the display system and its public [DisplayService]. */
    override fun install(context: ModuleContext) {
        val displaySystem = DefaultDisplaySystem(MinecraftDisplayCommands())
        val displayService = DefaultDisplayService(displaySystem, displaySystem)
        val services = context.services

        services.register<DisplaySystem>(displaySystem)
        services.register<DisplayLookup>(displaySystem)
        services.register<DisplayMutationPort>(displaySystem)
        services.register<PlaybackPort>(displaySystem)
        services.register<WatchPartyPort>(displaySystem)
        services.register(DisplayServices.DISPLAY, displayService)
    }
}

package com.dreamdisplaysx.platform.client.core.modules

import com.dreamdisplaysx.api.runtime.module.DreamDisplaysXModule
import com.dreamdisplaysx.api.runtime.module.ModuleContext
import com.dreamdisplaysx.api.runtime.registry.service.register
import com.dreamdisplaysx.platform.client.input.*

/** Installs display interaction, key binding, and input dispatch services. */
object ClientInputModule : DreamDisplaysXModule {
    /** The ID of this module. */
    override val id: String = "dreamdisplaysx:client_input"

    /** Dependencies of this module. */
    override val dependencies: List<String> = listOf(CoreDisplayModule.id)

    /** Installs the display interaction service, key binding registry, and input dispatch service. */
    override fun install(context: ModuleContext) {
        val services = context.services
        services.register<DisplayInteractionService>(MinecraftDisplayInteractionService)
        services.register<KeyBindingRegistry>(
            DefaultKeyBindingRegistry().apply {
                register(DisplayMenuInputHandler.OPEN_MENU_BINDING)
                // Every Controls-rebindable hotkey is also a registry entry, so a consumer that only
                // knows `KeyBindingRegistry` (e.g. the legacy right-click path) still resolves it.
                DisplayHotkeys.ALL
                    .filter { it.id != DisplayMenuInputHandler.OPEN_MENU_BINDING_ID }
                    .forEach(::register)
            },
        )
        services.register<InputHandler>(
            CompositeInputHandler().apply { register(DisplayMenuInputHandler()) },
        )
    }
}

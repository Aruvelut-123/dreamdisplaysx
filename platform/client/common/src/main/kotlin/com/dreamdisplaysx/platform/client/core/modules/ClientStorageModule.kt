package com.dreamdisplaysx.platform.client.core.modules

import com.dreamdisplaysx.api.runtime.module.DreamDisplaysXModule
import com.dreamdisplaysx.api.runtime.module.ModuleContext
import com.dreamdisplaysx.api.storage.service.keys.StorageServices
import com.dreamdisplaysx.platform.client.storage.DefaultStorageProvider

/** Installs the display snapshot registry and client settings store behind the storage service keys. */
object ClientStorageModule : DreamDisplaysXModule {
    /** The ID of this module. */
    override val id: String = "dreamdisplaysx:client_storage"

    /** Installs the storage service providers. */
    override fun install(context: ModuleContext) {
        val services = context.services
        val provider = DefaultStorageProvider
        services.register(StorageServices.DISPLAY_STORAGE, provider.displayStorage())
        services.register(StorageServices.CLIENT_SETTINGS, provider.clientSettingsStorage())
    }
}

package com.dreamdisplaysx.api.storage.service.keys

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.display.model.settings.ClientSettingsStorage
import com.dreamdisplaysx.api.runtime.registry.model.ServiceKey
import com.dreamdisplaysx.api.storage.service.DisplayStorageService

/**
 * Storage service keys.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
object StorageServices {
    /** Server-authoritative display snapshot registry. */
    val DISPLAY_STORAGE: ServiceKey<DisplayStorageService> =
        ServiceKey("dreamdisplaysx:display_storage", DisplayStorageService::class.java)

    /** Client-local per-display settings store. */
    val CLIENT_SETTINGS: ServiceKey<ClientSettingsStorage> =
        ServiceKey("dreamdisplaysx:client_settings_storage", ClientSettingsStorage::class.java)
}

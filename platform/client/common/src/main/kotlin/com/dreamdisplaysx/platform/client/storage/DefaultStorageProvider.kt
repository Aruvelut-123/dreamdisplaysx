package com.dreamdisplaysx.platform.client.storage

import com.dreamdisplaysx.api.display.model.settings.ClientSettingsStorage
import com.dreamdisplaysx.api.storage.service.DisplayStorageService
import com.dreamdisplaysx.api.storage.service.StorageProvider
import com.dreamdisplaysx.core.services.DisplayStorage as CoreDisplayStorage

/** Supplies the client's storage backends: the core display snapshot registry and the JSON settings store. */
object DefaultStorageProvider : StorageProvider {
    override fun displayStorage(): DisplayStorageService = CoreDisplayStorage
    override fun clientSettingsStorage(): ClientSettingsStorage = ClientSettingsStore
}

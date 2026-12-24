package com.dreamdisplaysx.api.display.service

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.display.model.property.DisplayId
import com.dreamdisplaysx.api.display.model.settings.DisplaySettings
import com.dreamdisplaysx.api.playback.model.DisplayAccess

/**
 * Display mutation port.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
interface DisplayMutationPort {
    /** Updates the display settings for [id]. */
    fun updateSettings(id: DisplayId, settings: DisplaySettings)

    /** Sets the URL for [id]. */
    fun setUrl(id: DisplayId, url: String?, lang: String? = null)

    /** Sets who may use [id]. */
    fun setAccess(id: DisplayId, access: DisplayAccess)

    /** Deletes [id]. */
    fun delete(id: DisplayId)

    /** Reports [id]. */
    fun report(id: DisplayId)
}

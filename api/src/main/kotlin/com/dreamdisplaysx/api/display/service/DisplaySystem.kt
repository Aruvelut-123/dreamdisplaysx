package com.dreamdisplaysx.api.display.service

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.display.event.DisplayEvent
import com.dreamdisplaysx.api.display.model.Display
import com.dreamdisplaysx.api.display.model.property.DisplayId
import com.dreamdisplaysx.api.playback.service.PlaybackPort
import com.dreamdisplaysx.api.watchparty.service.WatchPartyPort

/**
 * Display system.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
interface DisplaySystem :
    DisplayLookup,
    DisplayMutationPort,
    PlaybackPort,
    WatchPartyPort {
    /** Records a new display in the "system". */
    fun recordDisplay(display: Display)

    /** Removes a display from the "system". */
    fun removeDisplay(id: DisplayId)

    /** Clear displays from the system. */
    fun clearDisplays()

    /** Publishes a display event to all listeners. */
    fun publish(event: DisplayEvent)
}

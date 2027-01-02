package com.dreamdisplaysx.api.media.player

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi

/**
 * Purges any cached resolution for a media URL so the next resolve hits the network fresh.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
fun interface CacheInvalidator {
    fun invalidate(url: String)
}

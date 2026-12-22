package com.dreamdisplaysx.api.media.stream.service

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.media.stream.model.MediaStream
import com.dreamdisplaysx.api.media.stream.model.StreamPreferences
import com.dreamdisplaysx.api.media.stream.model.StreamSet

@DreamDisplaysXUnstableApi
interface StreamSelector {
    fun select(streams: List<MediaStream>, preferences: StreamPreferences): StreamSet
}

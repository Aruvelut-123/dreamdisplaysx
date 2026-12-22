package com.dreamdisplaysx.api.media.sink.service

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.media.sink.model.DecodedVideoFrame

/**
 * Consumer for decoded video frames. Usually implemented by a texture upload queue.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
fun interface VideoFrameSink {
    /** Accepts one decoded [frame]. */
    fun onFrame(frame: DecodedVideoFrame)

    companion object {
        /** Sink that intentionally drops every frame. */
        val DISCARD: VideoFrameSink = VideoFrameSink { }
    }
}

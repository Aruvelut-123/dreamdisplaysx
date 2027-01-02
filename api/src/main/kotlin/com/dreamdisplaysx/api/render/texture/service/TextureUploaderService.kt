package com.dreamdisplaysx.api.render.texture.service

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.media.sink.model.DecodedVideoFrame
import com.dreamdisplaysx.api.render.texture.model.TextureHandle

/**
 * Uploads decoded video frames into platform-owned textures.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
interface TextureUploaderService : AutoCloseable {
    /** True when the implementation can perform upload work asynchronously. */
    val supportsAsync: Boolean

    /** Largest supported texture dimension in pixels. */
    val maxTextureSize: Int

    /** Uploads [frame] and returns the texture handle that now contains it. */
    fun upload(frame: DecodedVideoFrame): TextureHandle

    /** Releases the platform texture represented by [handle]. */
    fun release(handle: TextureHandle)
}

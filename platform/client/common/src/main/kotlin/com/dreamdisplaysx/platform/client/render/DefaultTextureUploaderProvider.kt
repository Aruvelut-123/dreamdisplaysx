package com.dreamdisplaysx.platform.client.render

import com.dreamdisplaysx.api.render.texture.service.TextureUploaderFactory
import com.dreamdisplaysx.api.render.texture.service.TextureUploaderProvider

/** Supplies a [TextureUploaderFactory] backed by [AsyncTextureUploader]. */
object DefaultTextureUploaderProvider : TextureUploaderProvider {
    override fun create(): TextureUploaderFactory = TextureUploaderFactory { AsyncTextureUploader(stateCache = it) }
}

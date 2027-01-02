package com.dreamdisplaysx.api.render.service.keys

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.render.backend.service.RenderSurface
import com.dreamdisplaysx.api.render.service.DisplayRenderer
import com.dreamdisplaysx.api.render.texture.service.TextureUploaderFactory
import com.dreamdisplaysx.api.runtime.registry.model.ServiceKey

/**
 * Render service keys.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
object RenderServices {
    /** API surface renderer used to render registered [RenderSurface] instances. */
    val DISPLAY_RENDERER: ServiceKey<DisplayRenderer> =
        ServiceKey("dreamdisplaysx:display_renderer", DisplayRenderer::class.java)

    /** Factory for creating texture uploaders on a render context. */
    val TEXTURE_UPLOADER_FACTORY: ServiceKey<TextureUploaderFactory> =
        ServiceKey("dreamdisplaysx:texture_uploader_factory", TextureUploaderFactory::class.java)
}

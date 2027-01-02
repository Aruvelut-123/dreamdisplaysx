package com.dreamdisplaysx.platform.client.render

import com.dreamdisplaysx.api.render.service.DisplayRenderer
import com.dreamdisplaysx.api.render.backend.service.RendererProvider

/** Supplies the GPU-backed [DisplayRenderer] used to render registered surfaces. */
object DefaultRendererProvider : RendererProvider {
    override fun create(): DisplayRenderer = DefaultDisplayRenderer()
}

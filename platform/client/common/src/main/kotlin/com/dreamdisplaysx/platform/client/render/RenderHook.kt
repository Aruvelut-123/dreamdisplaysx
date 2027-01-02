package com.dreamdisplaysx.platform.client.render

import com.dreamdisplaysx.api.render.backend.service.RenderContext

/**
 * A hook that can be registered to be called during the rendering process. This allows for custom rendering logic to be
 * executed at specific points in the rendering pipeline.
 */
fun interface RenderHook {
    /** Called during rendering with the current [context]. */
    fun onRender(context: RenderContext)
}

package com.dreamdisplaysx.api.media.player

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi

/**
 * Runs a task on the platform's render thread (e.g. `Minecraft.getInstance().execute`).
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
fun interface RenderExecutor {
    fun execute(task: () -> Unit)
}

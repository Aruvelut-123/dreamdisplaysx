package com.dreamdisplaysx.api.runtime.module

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi

/**
 * Assembler.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
interface DreamDisplaysXRuntime : DreamDisplaysXApi, AutoCloseable {
    /** Registered module ids in registration order. */
    val registeredModuleIds: Set<String>

    /** Installed module ids in install order. */
    val installedModuleIds: Set<String>

    /** Registers [module]. If the runtime is already started, the module is installed immediately. */
    fun registerModule(module: DreamDisplaysXModule)

    /** Installs all registered modules in dependency order. */
    fun start()

    /** Uninstalls installed modules in reverse install order. */
    fun stop()

    /** Alias for [stop], allowing runtimes to be used with `use`. */
    override fun close() {
        stop()
    }
}

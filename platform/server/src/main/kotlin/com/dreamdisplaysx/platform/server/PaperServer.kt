package com.dreamdisplaysx.platform.server

import com.dreamdisplaysx.util.log.DreamLog
import com.dreamdisplaysx.util.log.DreamLog.Channel
import com.dreamdisplaysx.platform.server.credentials.SqlCredentialSyncBackend
import com.dreamdisplaysx.platform.server.credentials.CredentialActions
import com.dreamdisplaysx.platform.server.credentials.CredentialStore
import com.dreamdisplaysx.platform.server.api.PaperAddonHost
import com.dreamdisplaysx.platform.server.api.ServerAddonRuntime
import com.dreamdisplaysx.platform.server.api.ServerVetoes
import com.dreamdisplaysx.platform.server.api.toAddonDisplay
import com.dreamdisplaysx.core.addon.toVetoPosition
import com.dreamdisplaysx.platform.server.datatypes.display.PaperDisplayData
import com.dreamdisplaysx.platform.server.managers.DisplayManager
import com.dreamdisplaysx.platform.server.managers.StorageManager
import com.dreamdisplaysx.platform.server.meta.Scheduler
import com.dreamdisplaysx.platform.server.meta.ServerCoroutines
import com.dreamdisplaysx.platform.server.metrics.TelemetryMetrics
import com.dreamdisplaysx.platform.server.playback.*
import com.dreamdisplaysx.platform.server.proxy.ProxyBridge
import com.dreamdisplaysx.platform.server.registrar.ChannelRegistrar
import com.dreamdisplaysx.platform.server.registrar.CommandRegistrar
import com.dreamdisplaysx.platform.server.registrar.ListenerRegistrar
import com.dreamdisplaysx.platform.server.storage.StorageBackend
import com.dreamdisplaysx.platform.server.utils.net.PaperV2Networking
import io.github.arnodoelinger.platformweaver.PaperOnly
//? if >=1.20.5 {
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
//?} else
/*import com.dreamdisplaysx.platform.server.registrar.LegacyPaperCommands*/
import org.bstats.bukkit.Metrics
import org.bukkit.plugin.java.JavaPlugin
import org.jspecify.annotations.NullMarked
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * Entry point of `Dream DisplaysX` server-side plugin. `@PaperOnly` annotation is used when code relies on `Paper`-specific
 * API not present on vanilla loaders.
 */
@PaperOnly
@NullMarked
class PaperServer : JavaPlugin() {
    /** Storage manager for persistent data. */
    lateinit var storage: StorageManager

    /** Captures the plugin instance, loads config, and registers `Brigadier` commands before any worlds load. */
    override fun onLoad() {
        instance = this
        Companion.config = Config(this)
        // 1.20.5 added paper-api's own brigadier surface (`LifecycleEvents.COMMANDS`); older
        // Paper builds have neither, so the same tree goes in as a plain Bukkit command.
        //? if >=1.20.5 {
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            event.registrar().register(CommandRegistrar.buildDisplayCommand(), "Main Dream DisplaysX command")
        }
        //?} else
        /*LegacyPaperCommands.register(this, CommandRegistrar.buildDisplayCommand(), "Main Dream DisplaysX command")*/
    }

    /** Standard `Bukkit` hook, delegates to [doEnable] so reload commands can reuse the logic. */
    override fun onEnable() {
        doEnable()
    }

    /** Disables the plugin, disconnecting from the database and tearing down resources. */
    override fun onDisable() {
        doDisable()
    }

    /** Initializes scheduler, storage, listeners, channels, and metrics. Safe to call from a reload. */
    fun doEnable() {
        ServerCoroutines.warmUp()
        TelemetryMetrics.warmUp()

        Scheduler.init(this)

        val s = Companion.config.storage
        val backend = StorageBackend.fromConfig(s.type)
        storage = StorageManager(
            backend = backend, dataDir = dataFolder, tablePrefix = s.tablePrefix,
            host = s.host, port = s.port, database = s.database,
            username = s.username, password = s.password, useSSL = s.useSSL, jdbcUrl = s.jdbcUrl,
        )
        storage.createSchema()
        DisplayManager.register(storage.loadAllPaperDisplays())

        // The addon API has to be live before any addon can observe a display, and it resolves veto positions through
        // the same flattening the host uses, so both halves agree on where a display stands.
        ServerAddonRuntime.start(PaperAddonHost(), ServerVetoes.PositionResolver { data ->
            (data as? PaperDisplayData)?.toAddonDisplay()?.toVetoPosition()
        })

        WatchPartyManager.init(PaperPlaybackTransport)
        TimelineManager.init(PaperPlaybackTransport)
        PlaylistManager.init(PaperPlaybackTransport, storage.loadAllPlaylists())
        FullscreenBroadcastManager.init(PaperPlaybackTransport)
        FullscreenBroadcastManager.restore()
        PipPinManager.init(PaperPlaybackTransport)
        PipPinManager.restore()
        ScheduledPlaybackManager.init(PaperPlaybackTransport)
        ScheduledPlaybackManager.restoreOnStartup()

        ProxyBridge.init(Companion.config.proxy.enabled, Companion.config.proxy.clock_sync_interval)

        CredentialStore.init(dataFolder)

        // Set up credential sync in the same database as displays (SQLite or MySQL)
        try {
            val syncBackend = SqlCredentialSyncBackend(
                backend = backend, dataDir = dataFolder, tablePrefix = s.tablePrefix,
                host = s.host, port = s.port, database = s.database,
                username = s.username, password = s.password, useSSL = s.useSSL, jdbcUrl = s.jdbcUrl,
            )
            CredentialStore.loadFromSyncBackend(syncBackend)
            CredentialStore.setSyncBackend(syncBackend)
        } catch (e: Exception) {
            Companion.logger.warn("Failed to initialize credential sync backend.", e)
        }

        ListenerRegistrar.registerListeners(this)
        ChannelRegistrar.registerChannels(this)
        runRepeatingTasks()

        TelemetryMetrics.register(this, Metrics(this, 26488))
    }

    /** Calls the Paper-only scheduler registrar without requiring its symbol in Fabric compilation. */
    private fun runRepeatingTasks() {
        val registrarClass = Class.forName("com.dreamdisplaysx.platform.server.registrar.SchedulerRegistrar")
        val registrar = registrarClass.getField("INSTANCE").get(null)
        registrarClass.getMethod("runRepeatingTasks", PaperServer::class.java).invoke(registrar, this)
    }

    /**
     * Persists state and tears down resources. Safe to call from a reload.
     *
     * Each step is isolated.
     */
    fun doDisable() {
        if (!::storage.isInitialized) return
        disableStep("detach addon API") { ServerAddonRuntime.stop() }
        disableStep("save displays") { DisplayManager.save { data: PaperDisplayData -> storage.saveDisplay(data) } }
        disableStep("stop background IO") { ServerCoroutines.shutdown() }
        disableStep("close storage") { storage.disconnect() }
    }

    /** Runs one teardown [step], logging and swallowing whatever it throws. */
    private fun disableStep(what: String, step: () -> Unit) {
        runCatching(step).onFailure { Companion.logger.error("Failed to $what while disabling.", it) }
    }

    companion object {
        /**
         * Logger for the teardown/boot call sites that write `Companion.logger.warn(...)`.
         *
         * Note that `getInstance().logger.warning(...)` (in `DisplayManager`) does NOT reach this
         * property: `JavaPlugin.getLogger()` is an instance member and shadows it, so those two calls
         * stay on `java.util.logging`.
         */
        val logger: Channel = DreamLog.of("Plugin")

        /** Mod config (`Fabric` server included). */
        lateinit var config: Config

        /** Returns the singleton plugin instance. */
        fun getInstance(): PaperServer = instance

        /** Forces `Bukkit` to disable this plugin (used when fatal startup errors occur). */
        fun disablePlugin() {
            instance.server.pluginManager.disablePlugin(instance)
        }

        /** The plugin instance. */
        private lateinit var instance: PaperServer
    }
}

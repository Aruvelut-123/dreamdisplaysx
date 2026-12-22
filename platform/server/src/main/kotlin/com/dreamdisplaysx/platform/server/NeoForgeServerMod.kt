package com.dreamdisplaysx.platform.server

import com.dreamdisplaysx.platform.client.Initializer
import com.dreamdisplaysx.platform.server.listeners.NeoForgePlayerListener
import com.dreamdisplaysx.platform.server.listeners.NeoForgeProtectionListener
import com.dreamdisplaysx.platform.server.listeners.NeoForgeSelectionListener
import com.dreamdisplaysx.platform.server.managers.StorageManager
import com.dreamdisplaysx.platform.server.managers.VanillaSelectionVisualizer
import com.dreamdisplaysx.platform.server.registrar.NeoForgeCommandRegistrar
import com.dreamdisplaysx.platform.server.utils.net.NeoForgeNetworkingAdapter
import com.dreamdisplaysx.platform.server.utils.net.NeoForgeProxyNetworking
import com.dreamdisplaysx.platform.server.utils.net.NeoForgeV2Networking
import com.dreamdisplaysx.platform.server.utils.net.NeoForgeV3Networking
import com.dreamdisplaysx.platform.server.utils.net.NeoForgeV1Detector
import com.dreamdisplaysx.platform.server.utils.net.VanillaNetworking
import io.github.arnodoelinger.platformweaver.NeoForgeOnly
import net.minecraft.core.registries.Registries
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.storage.LevelResource
import net.neoforged.bus.api.IEventBus
import net.neoforged.bus.api.SubscribeEvent
import net.neoforged.fml.common.Mod
import net.neoforged.fml.loading.FMLPaths
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.server.ServerStartedEvent
import net.neoforged.neoforge.event.server.ServerStoppingEvent
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent
import net.neoforged.neoforge.registries.RegisterEvent
import com.dreamdisplaysx.util.log.DreamLog

/**
 * `NeoForge`-specific implementation of [PaperServer]. See `FabricServer.kt` for the `Fabric`
 * mirror and `VanillaBootstrap.kt` for the storage / playback bring-up shared by both.
 */
@NeoForgeOnly
@Mod(Initializer.MOD_ID)
class NeoForgeServer(modEventBus: IEventBus) {
    init {
        logger.info("Initializing server-side mod...")

        configInstance = VanillaConfig(FMLPaths.CONFIGDIR.get().resolve("dreamdisplaysx").toFile())
        VanillaServerState.config = configInstance
        VanillaServerState.serverVersion = serverVersion
        VanillaServerState.platformName = "neoforge"
        VanillaNetworking.adapter = NeoForgeNetworkingAdapter

        modEventBus.addListener(::registerPayloads)
        NeoForge.EVENT_BUS.register(this)
        NeoForge.EVENT_BUS.register(NeoForgePlayerListener)
        NeoForge.EVENT_BUS.register(NeoForgeProtectionListener)
        NeoForge.EVENT_BUS.register(NeoForgeSelectionListener)
        NeoForge.EVENT_BUS.addListener(NeoForgeCommandRegistrar::register)

        logger.info("Server-side initialization complete.")
    }


    /** Registers all custom payload types for clientbound and serverbound play channels. */
    private fun registerPayloads(event: RegisterPayloadHandlersEvent) {
        val registrar = event.registrar(Initializer.MOD_ID).optional().versioned("1")
        NeoForgeV2Networking.registerReceivers(registrar)
        NeoForgeV3Networking.registerReceivers(registrar)
        NeoForgeV1Detector.registerReceivers(registrar)
        NeoForgeProxyNetworking.registerReceivers(registrar)
    }

    /** Storage bring-up, display registration, and repeating tasks; covers dedicated + integrated servers alike. */
    @SubscribeEvent
    fun onServerStarted(event: ServerStartedEvent) {
        val server = event.server
        val dataDir = server.getWorldPath(LevelResource.LEVEL_DATA_FILE)
            .parent.resolve("dreamdisplaysx").toFile().also { it.mkdirs() }

        VanillaServerState.server = server
        VanillaBootstrap.onServerStarted(server, dataDir)

        VanillaSelectionVisualizer.startParticleTask(server)

        logger.info("Server started. Storage connected.")
    }

    /** Persists state and tears down resources. */
    @SubscribeEvent
    fun onServerStopping(event: ServerStoppingEvent) {
        VanillaSelectionVisualizer.stopParticleTask()
        logger.info("Server stopping. Saving displays...")
        VanillaBootstrap.onServerStopping()
    }

    companion object {
        /** Logger. */
        val logger = DreamLog.of("Server")

        /** The mod version string, read from the bundled, Gradle-templated `version.txt` resource. */
        val serverVersion: String? by lazy {
            runCatching {
                NeoForgeServer::class.java.classLoader
                    .getResourceAsStream("assets/dreamdisplaysx/version.txt")
                    ?.use { it.readBytes().decodeToString().trim() }
            }.getOrNull()
        }

        private lateinit var configInstance: VanillaConfig

        val config: VanillaConfig; get() = configInstance
        val server: MinecraftServer?; get() = VanillaServerState.server
        val storage: StorageManager?; get() = VanillaServerState.storage
    }
}

package com.dreamdisplaysx.platform.client.platform

import com.dreamdisplaysx.platform.client.Initializer
import com.dreamdisplaysx.api.platform.identity.Platform
import com.dreamdisplaysx.api.platform.identity.PlatformId
import com.dreamdisplaysx.api.platform.capability.PlatformLogger
import com.dreamdisplaysx.api.platform.capability.PlatformPaths
import com.dreamdisplaysx.api.platform.capability.PlatformScheduler
import com.dreamdisplaysx.api.platform.identity.PlatformSide
import com.dreamdisplaysx.util.GeneralUtil
import net.neoforged.fml.ModList
import net.neoforged.fml.loading.FMLEnvironment
import net.neoforged.fml.loading.FMLPaths
import java.nio.file.Path

/** NeoForge client [Platform]. Versions come from [ModList]; paths from [FMLPaths]. */
object NeoForgePlatform : Platform {

    override val platformId: PlatformId = PlatformId.NEOFORGE
    override val id: String get() = platformId.wire
    override val side: PlatformSide = PlatformSide.CLIENT

    override val minecraftVersion: String by lazy {
        ModList.get().getModContainerById("minecraft")
            .map { it.modInfo.version.toString() }
            .orElse("unknown")
    }

    override val modVersion: String by lazy {
        ModList.get().getModContainerById(Initializer.MOD_ID)
            .map { it.modInfo.version.toString() }
            .orElse(GeneralUtil.getModVersion())
    }

    override val scheduler: PlatformScheduler = MinecraftClientScheduler
    override val logger: PlatformLogger = Slf4jPlatformLogger("DreamDisplaysX")

    /** Mirrors the mod's existing layout: `config/dreamdisplaysx` for config and caches, `libs` for binaries. */
    override val paths: PlatformPaths = object : PlatformPaths {
        override val configDir: Path get() = FMLPaths.CONFIGDIR.get().resolve(Initializer.MOD_ID)
        override val cacheDir: Path get() = configDir.resolve("yt-cache")
        override val dataDir: Path get() = FMLPaths.GAMEDIR.get().resolve("libs")
        override val modDir: Path get() = FMLPaths.MODSDIR.get()
    }

    override val isDevEnvironment: Boolean
        get() =
            //? if >=1.21.11 {
            !FMLEnvironment.isProduction()
    //?} else
    /*!FMLEnvironment.production*/
}

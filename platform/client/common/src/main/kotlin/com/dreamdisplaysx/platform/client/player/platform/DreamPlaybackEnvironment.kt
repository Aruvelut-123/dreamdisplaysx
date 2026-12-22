package com.dreamdisplaysx.platform.client.player.platform

import com.dreamdisplaysx.api.media.service.keys.MediaServices
import com.dreamdisplaysx.api.media.player.*
import com.dreamdisplaysx.api.media.source.service.MediaResolverRegistry
import com.dreamdisplaysx.api.media.stream.service.StreamSelector
import com.dreamdisplaysx.api.runtime.registry.service.get
import com.dreamdisplaysx.media.player.MediaPlayer
import com.dreamdisplaysx.media.source.bilibili.BilibiliResolver
import com.dreamdisplaysx.media.source.direct.DirectStreamResolver
import com.dreamdisplaysx.media.source.kick.KickResolver
import com.dreamdisplaysx.media.source.twitch.TwitchResolver
import com.dreamdisplaysx.media.source.vimeo.VimeoResolver
import com.dreamdisplaysx.platform.client.core.DreamServices
import com.dreamdisplaysx.platform.client.managers.ClientStateManager
import com.dreamdisplaysx.platform.client.render.DisplayYuvRenderTypes
import com.dreamdisplaysx.platform.client.render.GpuFrameUploader
import net.minecraft.client.Minecraft

/**
 * Minecraft-client implementation of [PlaybackEnvironment]: bridges the platform-agnostic media
 * player to the live client configuration, the render thread, the GPU uploader, the URL cache, and
 * the service registry. One shared instance is passed to every [MediaPlayer].
 */
object DreamPlaybackEnvironment : PlaybackEnvironment {
    /** Live playback config backed by the client config and state. */
    override val config: PlaybackConfig = object : PlaybackConfig {
        /** Default volume for new displays. */
        override val defaultDisplayVolume: Double get() = ClientStateManager.config.defaultDisplayVolume

        /** Whether to use hardware acceleration. */
        override val useHwAccel: Boolean get() = ClientStateManager.config.useHwAccel

        /** Is the client premium? */
        override val isPremium: Boolean get() = ClientStateManager.isPremium

        /** Active GPU YUV render type. */
        override val gpuYuvActive: Boolean get() = DisplayYuvRenderTypes.active

        /** Hardware-accelerated decode candidates — libvlc auto-detects internally. */
        override val hwAccelCandidates: List<String> get() = emptyList()

        /** Opt-in switch for the standalone FFmpeg demux+decode pipeline (all platforms). */
        override val ffmpegPipelineEnabled: Boolean
            get() = ClientStateManager.config.enableFfmpegPipeline

        /** Preferred Bilibili CDN mirror host, or auto-select by probe when unset / `"auto"`. */
        override val bilibiliCdnMirror: String? get() =
            ClientStateManager.config.bilibiliCdnMirror.ifBlank { null }
    }

    /** Runs tasks on Minecraft's render/main thread. */
    override val renderExecutor: RenderExecutor =
        RenderExecutor { task -> Minecraft.getInstance().execute(task) }

    /** Creates per-player GPU frame uploaders. */
    override val uploaderFactory: FrameUploaderFactory = FrameUploaderFactory { GpuFrameUploader() as FrameUploader }

    /**
     * Invalidates every resolved-URL cache for a stream (Twitch, Vimeo, Kick, Bilibili, direct),
     * forcing a fresh resolve on next play.
     */
    override val cacheInvalidator: CacheInvalidator = CacheInvalidator { url ->
        TwitchResolver.invalidate(url)
        VimeoResolver.invalidate(url)
        KickResolver.invalidate(url)
        BilibiliResolver.invalidate(url)
        DirectStreamResolver.invalidate(url)
    }

    /** The registered media resolver chain. */
    override fun resolverChain(): MediaResolverRegistry = DreamServices.registry.get(MediaServices.RESOLVER_REGISTRY)

    /** The registered stream selector. */
    override fun streamSelector(): StreamSelector = DreamServices.registry.get<StreamSelector>()
}

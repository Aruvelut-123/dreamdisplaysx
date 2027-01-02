package com.dreamdisplaysx.platform.client.core.modules

import com.dreamdisplaysx.api.display.service.keys.DisplayServices
import com.dreamdisplaysx.api.playback.service.PlaybackPort
import com.dreamdisplaysx.api.playback.service.keys.PlaybackServices
import com.dreamdisplaysx.api.runtime.module.DreamDisplaysXModule
import com.dreamdisplaysx.api.runtime.module.ModuleContext
import com.dreamdisplaysx.api.runtime.registry.service.get
import com.dreamdisplaysx.api.runtime.registry.service.register
import com.dreamdisplaysx.api.watchparty.service.WatchPartyPort
import com.dreamdisplaysx.api.watchparty.service.keys.WatchPartyServices
import com.dreamdisplaysx.core.services.DefaultPlaybackService
import com.dreamdisplaysx.core.services.DefaultWatchPartyService
import com.dreamdisplaysx.media.runtime.session.DefaultMediaSessionManager
import com.dreamdisplaysx.media.runtime.session.MediaSessionManager

/** Installs playback, media-session, and watch-party services backed by the core display ports. */
object CorePlaybackModule : DreamDisplaysXModule {
    /** The ID of this module. */
    override val id: String = "dreamdisplaysx:core_playback"

    /** Dependencies of this module. */
    override val dependencies: List<String> = listOf(CoreDisplayModule.id)

    /** Installs the playback service, media-session manager, and watch-party service. */
    override fun install(context: ModuleContext) {
        val services = context.services
        val playbackService = DefaultPlaybackService(services.get<PlaybackPort>())

        services.register(PlaybackServices.PLAYBACK, playbackService)
        services.register<MediaSessionManager>(
            DefaultMediaSessionManager(playbackService, services.get(DisplayServices.DISPLAY)),
        )
        services.register(WatchPartyServices.WATCH_PARTY, DefaultWatchPartyService(services.get<WatchPartyPort>()))
    }
}

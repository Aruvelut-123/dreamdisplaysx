package com.dreamdisplaysx.media.source

import com.dreamdisplaysx.api.media.source.service.MediaResolverService
import com.dreamdisplaysx.api.media.source.service.MediaResolverProvider
import com.dreamdisplaysx.media.source.bilibili.BilibiliResolver
import com.dreamdisplaysx.media.source.direct.DirectStreamResolver
import com.dreamdisplaysx.media.source.ingest.IngestResolver
import com.dreamdisplaysx.media.source.kick.KickResolver
import com.dreamdisplaysx.media.source.twitch.TwitchResolver
import com.dreamdisplaysx.media.source.vimeo.VimeoResolver

/**
 * Built-in resolver chain, fastest first: direct URL probe, then in-process platform resolvers
 * (Twitch, Vimeo, Kick, Bilibili). Live ingest endpoints (screen sharing) are claimed by [IngestResolver].
 */
object DefaultMediaResolverProvider : MediaResolverProvider {
    override fun resolvers(): List<MediaResolverService> = listOf(
        DirectStreamResolver,
        IngestResolver,
        TwitchResolver,
        VimeoResolver,
        KickResolver,
        BilibiliResolver,
    )
}

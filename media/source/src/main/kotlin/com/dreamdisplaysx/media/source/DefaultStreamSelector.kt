package com.dreamdisplaysx.media.source

import com.dreamdisplaysx.util.log.DreamLog
import com.dreamdisplaysx.api.media.stream.model.MediaStream
import com.dreamdisplaysx.api.media.stream.model.MediaStreamType
import com.dreamdisplaysx.api.media.stream.model.StreamPreferences
import com.dreamdisplaysx.api.media.stream.model.StreamSet
import com.dreamdisplaysx.api.media.stream.service.StreamSelector
import com.dreamdisplaysx.media.player.stream.MediaStreamSelector

/**
 * Default [StreamSelector] backed by [MediaStreamSelector]. Picks the closest video stream to
 * [StreamPreferences.maxHeight] and the best-matching audio track for [StreamPreferences.preferredAudioLanguage].
 */
class DefaultStreamSelector : StreamSelector {
    /** Logger. */
    private val logger = DreamLog.of("DefaultStreamSelector")

    /** Whether to log debug messages. */
    private val debug: Boolean
        get() = System.getProperty("dreamdisplaysx.debug")?.toBoolean() == true
                || System.getenv("DREAMDISPLAYSX_DEBUG").let { it == "1" || it.equals("true", ignoreCase = true) }

    /** Whether to prefer progressive audio over adaptive. */
    private val preferProgressiveAudio: Boolean =
        System.getProperty("dreamdisplaysx.audio.preferProgressive", "true").toBoolean()

    /** Selects the best video and audio streams from [streams] based on [preferences]. */
    override fun select(streams: List<MediaStream>, preferences: StreamPreferences): StreamSet {
        val videoStreams = streams.filter { it.type.hasVideo }
        val audioStreams = streams.filter { it.type == MediaStreamType.AUDIO }

        val targetHeight = preferences.maxHeight ?: 1080
        val lang = preferences.preferredAudioLanguage ?: ""

        val video = MediaStreamSelector.pickVideo(videoStreams, targetHeight, preferences.preferFps60)
            ?: videoStreams.firstOrNull()
        val adaptiveAudio = MediaStreamSelector.pickAudio(audioStreams, lang, video)
            ?: audioStreams.firstOrNull()

        val progressiveAudio = video?.takeIf { it.type == MediaStreamType.VIDEO_AUDIO }
            ?: streams.filter { it.type == MediaStreamType.VIDEO_AUDIO }.maxByOrNull { it.bitrate ?: 0 }

        val muxedHls = video?.type == MediaStreamType.VIDEO_AUDIO &&
                (video.url.contains(".m3u8") || video.url.contains(".ttvnw.net/"))

        val audio = when {
            muxedHls && adaptiveAudio != null && !adaptiveAudio.type.hasVideo -> adaptiveAudio
            preferProgressiveAudio && progressiveAudio != null -> progressiveAudio
            else -> adaptiveAudio
        }

        if (debug) {
            logger.debug(
                "Video stream ${
                    MediaStreamSelector.describeVideoChoice(
                        video,
                        targetHeight,
                        preferences.preferFps60
                    )
                } " +
                        "candidates=${videoStreams.size} preferFps60=${preferences.preferFps60}.",
            )
        }

        return StreamSet(videoStream = video, audioStream = audio, allStreams = streams)
    }
}

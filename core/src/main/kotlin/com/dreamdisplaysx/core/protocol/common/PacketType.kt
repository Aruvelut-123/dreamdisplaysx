package com.dreamdisplaysx.core.protocol.common

import com.dreamdisplaysx.api.protocol.model.PacketDirection
import com.dreamdisplaysx.core.protocol.common.packets.ClearCache
import com.dreamdisplaysx.core.protocol.common.packets.ClientHello
import com.dreamdisplaysx.core.protocol.common.packets.DreamPacket
import com.dreamdisplaysx.core.protocol.common.packets.DisplayDelete
import com.dreamdisplaysx.core.protocol.common.packets.DisplayInfo
import com.dreamdisplaysx.core.protocol.common.packets.DisplaySync
import com.dreamdisplaysx.core.protocol.common.packets.FullscreenAck
import com.dreamdisplaysx.core.protocol.common.packets.FullscreenState
import com.dreamdisplaysx.core.protocol.common.packets.PipPin
import com.dreamdisplaysx.core.protocol.common.packets.PlaybackCommand
import com.dreamdisplaysx.core.protocol.common.packets.PlatformCredentials
import com.dreamdisplaysx.core.protocol.common.packets.PlaylistCommand
import com.dreamdisplaysx.core.protocol.common.packets.PlaylistState
import com.dreamdisplaysx.core.protocol.common.packets.RadiusPreview
import com.dreamdisplaysx.core.protocol.common.packets.RemotePlaybackToggle
import com.dreamdisplaysx.core.protocol.common.packets.RemoteControlOpen
import com.dreamdisplaysx.core.protocol.common.packets.ReportDisplay
import com.dreamdisplaysx.core.protocol.common.packets.ReportDuration
import com.dreamdisplaysx.core.protocol.common.packets.ReportPosition
import com.dreamdisplaysx.core.protocol.common.packets.RequestSync
import com.dreamdisplaysx.core.protocol.common.packets.ServerHello
import com.dreamdisplaysx.core.protocol.common.packets.SameContentState
import com.dreamdisplaysx.core.protocol.common.packets.SetDisplaysEnabled
import com.dreamdisplaysx.core.protocol.common.packets.SetLocked
import com.dreamdisplaysx.core.protocol.common.packets.SetMode
import com.dreamdisplaysx.core.protocol.common.packets.SetVideo
import com.dreamdisplaysx.core.protocol.common.packets.WatchPartyControl
import com.dreamdisplaysx.core.protocol.common.packets.WatchPartyStart
import com.dreamdisplaysx.core.protocol.common.packets.WatchPartyState
import kotlin.reflect.KClass

/**
 * Append-only protocol-v2 packet type ids; wire-protocol stable, never reuse or renumber.
 */
enum class PacketType(
    val id: Int,
    val packetClass: KClass<out DreamPacket>,
    val direction: PacketDirection,
) {
    CLIENT_HELLO(1, ClientHello::class, PacketDirection.CLIENT_TO_SERVER),
    SERVER_HELLO(2, ServerHello::class, PacketDirection.SERVER_TO_CLIENT),
    DISPLAY_INFO(3, DisplayInfo::class, PacketDirection.SERVER_TO_CLIENT),
    DISPLAY_DELETE(4, DisplayDelete::class, PacketDirection.BIDIRECTIONAL),
    DISPLAY_SYNC(5, DisplaySync::class, PacketDirection.BIDIRECTIONAL),
    REQUEST_SYNC(6, RequestSync::class, PacketDirection.CLIENT_TO_SERVER),
    SET_VIDEO(7, SetVideo::class, PacketDirection.CLIENT_TO_SERVER),
    SET_LOCKED(8, SetLocked::class, PacketDirection.CLIENT_TO_SERVER),
    REPORT_DISPLAY(9, ReportDisplay::class, PacketDirection.CLIENT_TO_SERVER),
    SET_DISPLAYS_ENABLED(10, SetDisplaysEnabled::class, PacketDirection.BIDIRECTIONAL),
    CLEAR_CACHE(11, ClearCache::class, PacketDirection.SERVER_TO_CLIENT),
    PLAYBACK_COMMAND(12, PlaybackCommand::class, PacketDirection.CLIENT_TO_SERVER),
    SET_MODE(13, SetMode::class, PacketDirection.CLIENT_TO_SERVER),
    WATCH_PARTY_START(14, WatchPartyStart::class, PacketDirection.CLIENT_TO_SERVER),
    WATCH_PARTY_CONTROL(15, WatchPartyControl::class, PacketDirection.CLIENT_TO_SERVER),
    WATCH_PARTY_STATE(16, WatchPartyState::class, PacketDirection.SERVER_TO_CLIENT),
    FULLSCREEN_STATE(17, FullscreenState::class, PacketDirection.SERVER_TO_CLIENT),
    FULLSCREEN_ACK(18, FullscreenAck::class, PacketDirection.CLIENT_TO_SERVER),
    RADIUS_PREVIEW(19, RadiusPreview::class, PacketDirection.SERVER_TO_CLIENT),
    PIP_PIN(20, PipPin::class, PacketDirection.CLIENT_TO_SERVER),
    REPORT_DURATION(21, ReportDuration::class, PacketDirection.CLIENT_TO_SERVER),
    REMOTE_PLAYBACK_TOGGLE(22, RemotePlaybackToggle::class, PacketDirection.SERVER_TO_CLIENT),
    REPORT_POSITION(23, ReportPosition::class, PacketDirection.CLIENT_TO_SERVER),
    PLATFORM_CREDENTIALS(27, PlatformCredentials::class, PacketDirection.SERVER_TO_CLIENT),
    SAME_CONTENT_STATE(28, SameContentState::class, PacketDirection.SERVER_TO_CLIENT),
    REMOTE_CONTROL_OPEN(29, RemoteControlOpen::class, PacketDirection.SERVER_TO_CLIENT),
    PLAYLIST_STATE(30, PlaylistState::class, PacketDirection.SERVER_TO_CLIENT),
    PLAYLIST_COMMAND(31, PlaylistCommand::class, PacketDirection.CLIENT_TO_SERVER);

    companion object {
        private val byId = entries.associateBy { it.id }

        init {
            require(byId.size == entries.size) { "Duplicate protocol packet type ids." }
        }

        fun fromId(id: Int): PacketType? = byId[id]
    }
}

@file:OptIn(ExperimentalSerializationApi::class)

package com.dreamdisplaysx.core.protocol.common

import com.dreamdisplaysx.api.protocol.ProtocolGeneration
import com.dreamdisplaysx.api.protocol.model.PacketDirection
import com.dreamdisplaysx.core.protocol.common.packets.ClearCache
import com.dreamdisplaysx.core.protocol.common.packets.DreamPacket
import com.dreamdisplaysx.core.protocol.common.packets.ClientHello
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
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import kotlin.reflect.KClass
import kotlin.reflect.cast

/** Wire frame for the `dreamdisplaysx:v2` channel: a type id plus the encoded packet bytes. */
@Serializable
data class Envelope(
    @ProtoNumber(1) val type: Int = 0,
    @ProtoNumber(2) val payload: ByteArray = ByteArray(0),
) {
    override fun equals(other: Any?): Boolean =
        other is Envelope && type == other.type && payload.contentEquals(other.payload)

    override fun hashCode(): Int = 31 * type + payload.contentHashCode()
}

/** Maps type ids to packet serializers; wraps packets into [Envelope] for wire encoding / decoding. */
object PacketRegistry {
    private val proto = ProtoBuf { encodeDefaults = false }

    private class Entry<T : DreamPacket>(
        val packetType: PacketType,
        val type: KClass<T>,
        val serializer: KSerializer<T>,
    ) {
        val id: Int get() = packetType.id
        val direction: PacketDirection get() = packetType.direction

        /** Encodes [packet], which [entryOf] guarantees is an instance of [type]. */
        fun encode(proto: ProtoBuf, packet: DreamPacket): ByteArray = proto.encodeToByteArray(serializer, type.cast(packet))
    }

    private val entries: List<Entry<out DreamPacket>> = listOf(
        Entry(PacketType.CLIENT_HELLO, ClientHello::class, ClientHello.serializer()),
        Entry(PacketType.SERVER_HELLO, ServerHello::class, ServerHello.serializer()),
        Entry(PacketType.DISPLAY_INFO, DisplayInfo::class, DisplayInfo.serializer()),
        Entry(PacketType.DISPLAY_DELETE, DisplayDelete::class, DisplayDelete.serializer()),
        Entry(PacketType.DISPLAY_SYNC, DisplaySync::class, DisplaySync.serializer()),
        Entry(PacketType.REQUEST_SYNC, RequestSync::class, RequestSync.serializer()),
        Entry(PacketType.SET_VIDEO, SetVideo::class, SetVideo.serializer()),
        Entry(PacketType.SET_LOCKED, SetLocked::class, SetLocked.serializer()),
        Entry(PacketType.REPORT_DISPLAY, ReportDisplay::class, ReportDisplay.serializer()),
        Entry(PacketType.SET_DISPLAYS_ENABLED, SetDisplaysEnabled::class, SetDisplaysEnabled.serializer()),
        Entry(PacketType.CLEAR_CACHE, ClearCache::class, ClearCache.serializer()),
        Entry(PacketType.PLAYBACK_COMMAND, PlaybackCommand::class, PlaybackCommand.serializer()),
        Entry(PacketType.SET_MODE, SetMode::class, SetMode.serializer()),
        Entry(PacketType.WATCH_PARTY_START, WatchPartyStart::class, WatchPartyStart.serializer()),
        Entry(PacketType.WATCH_PARTY_CONTROL, WatchPartyControl::class, WatchPartyControl.serializer()),
        Entry(PacketType.WATCH_PARTY_STATE, WatchPartyState::class, WatchPartyState.serializer()),
        Entry(PacketType.FULLSCREEN_STATE, FullscreenState::class, FullscreenState.serializer()),
        Entry(PacketType.FULLSCREEN_ACK, FullscreenAck::class, FullscreenAck.serializer()),
        Entry(PacketType.RADIUS_PREVIEW, RadiusPreview::class, RadiusPreview.serializer()),
        Entry(PacketType.PIP_PIN, PipPin::class, PipPin.serializer()),
        Entry(PacketType.REPORT_DURATION, ReportDuration::class, ReportDuration.serializer()),
        Entry(PacketType.REMOTE_PLAYBACK_TOGGLE, RemotePlaybackToggle::class, RemotePlaybackToggle.serializer()),
        Entry(PacketType.REMOTE_CONTROL_OPEN, RemoteControlOpen::class, RemoteControlOpen.serializer()),
        Entry(PacketType.REPORT_POSITION, ReportPosition::class, ReportPosition.serializer()),
        Entry(PacketType.PLATFORM_CREDENTIALS, PlatformCredentials::class, PlatformCredentials.serializer()),
        Entry(PacketType.SAME_CONTENT_STATE, SameContentState::class, SameContentState.serializer()),
        Entry(PacketType.PLAYLIST_STATE, PlaylistState::class, PlaylistState.serializer()),
        Entry(PacketType.PLAYLIST_COMMAND, PlaylistCommand::class, PlaylistCommand.serializer()),
    )

    private val byId = entries.associateBy { it.id }
    private val byType = entries.associateBy { it.type }

    init {
        require(byId.size == entries.size) { "Duplicate packet type ids." }
        require(byType.size == entries.size) { "Duplicate packet classes." }
        require(entries.map { it.packetType }.toSet() == PacketType.entries.toSet()) {
            "PacketRegistry must bind every PacketType exactly once."
        }
        entries.forEach { entry ->
            require(entry.type == entry.packetType.packetClass) {
                "Packet type ${entry.packetType} is bound to ${entry.packetType.packetClass.simpleName}, " +
                        "but registry entry uses ${entry.type.simpleName}."
            }
        }
    }

    /** Encodes [packet] into envelope bytes ready for the `dreamdisplaysx:v2` channel. */
    fun encode(packet: DreamPacket): ByteArray {
        val entry = entryOf(packet)
        val payload = entry.encode(proto, packet)
        return proto.encodeToByteArray(Envelope.serializer(), Envelope(entry.id, payload))
    }

    /** Decodes envelope bytes; returns null for unknown type ids (newer peer, skip silently). */
    fun decode(bytes: ByteArray): DreamPacket? {
        val envelope = proto.decodeFromByteArray(Envelope.serializer(), bytes)
        val entry = byId[envelope.type] ?: return null
        return proto.decodeFromByteArray(entry.serializer, envelope.payload)
    }

    /** Encodes one packet into a generation-3 envelope. */
    fun encodeV3(packet: DreamPacket): ByteArray = encodeV3(listOf(packet))

    /** Encodes several packets into one generation-3 batch envelope. */
    fun encodeV3(packets: List<DreamPacket>): ByteArray {
        val frames = packets.map { packet ->
            val entry = entryOf(packet)
            V3Envelope.Packet(entry.id, entry.encode(proto, packet))
        }
        return proto.encodeToByteArray(
            V3Envelope.serializer(),
            V3Envelope(ProtocolGeneration.V3, frames),
        )
    }

    /** Decodes a generation-3 batch, skipping unknown packet ids for forward compatibility. */
    fun decodeV3(bytes: ByteArray): List<DreamPacket> {
        val envelope = proto.decodeFromByteArray(V3Envelope.serializer(), bytes)
        require(envelope.generation == ProtocolGeneration.V3) {
            "Unsupported protocol generation ${envelope.generation}; expected ${ProtocolGeneration.V3}."
        }
        return envelope.packets.mapNotNull { frame ->
            val entry = byId[frame.type] ?: return@mapNotNull null
            proto.decodeFromByteArray(entry.serializer, frame.payload)
        }
    }

    /** Decodes a generation-3 batch and validates every packet direction. */
    fun decodeV3(bytes: ByteArray, inbound: PacketDirection): List<DreamPacket> =
        decodeV3(bytes).also { packets ->
            packets.forEach { packet ->
                val direction = directionOf(packet)
                require(direction == inbound || direction == PacketDirection.BIDIRECTIONAL) {
                    "Packet ${packet::class.simpleName} travels $direction; not acceptable inbound as $inbound."
                }
            }
        }

    /** Decodes envelope bytes, validating packet direction matches [inbound]; rejects packets from invalid directions. */
    fun decode(bytes: ByteArray, inbound: PacketDirection): DreamPacket? {
        val packet = decode(bytes) ?: return null
        val direction = directionOf(packet)
        require(direction == inbound || direction == PacketDirection.BIDIRECTIONAL) {
            "Packet ${packet::class.simpleName} travels $direction; not acceptable inbound as $inbound."
        }
        return packet
    }

    /** The registered travel direction of [packet]'s type. */
    fun directionOf(packet: DreamPacket): PacketDirection = entryOf(packet).direction

    /** Descriptors of every registered packet, in id order; feeds the .proto schema generator. */
    val schemaDescriptors: List<SerialDescriptor>
        get() = entries.map { it.serializer.descriptor }

    private fun entryOf(packet: DreamPacket): Entry<out DreamPacket> =
        byType[packet::class] ?: error("Unregistered packet type: ${packet::class.simpleName}.")
}

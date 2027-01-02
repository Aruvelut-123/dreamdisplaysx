package com.dreamdisplaysx.media.player.ffmpeg

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/**
 * Self-contained blob describing a decodable slice of video, captured when a local
 * display is softly unloaded and replayed without touching the network.
 *
 * The blob is the outer envelope around a [ReplayPacketRing] snapshot:
 *
 * ```
 * "DDS1"          4 bytes  magic
 * version         1 byte   (= 1)
 * width           4 bytes  display width at capture time
 * height          4 bytes
 * codecLen        2 bytes  UTF-8 length of the codec name
 * codec           codecLen bytes  ("h264", "hevc", ...)
 * extraLen        4 bytes  -1 when there is no extradata
 * extradata       extraLen bytes  (AVCC / Annex-B parameter sets)
 * ringLen         4 bytes
 * ring            ringLen bytes   (ReplayPacketRing.snapshot() format)
 * ```
 *
 * Every multi-byte integer is little-endian to match [ReplayPacketRing].
 */
internal object ReplaySnapshot {

    private val MAGIC = byteArrayOf('D'.code.toByte(), 'D'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte())
    private const val VERSION = 1

    /** Decoded snapshot. */
    class Content(
        @JvmField val width: Int,
        @JvmField val height: Int,
        @JvmField val codecName: String,
        @JvmField val extradata: ByteArray?,
        @JvmField val ring: ReplayPacketRing.Parsed,
    ) {
        val packets: List<ReplayPacketRing.StoredPacket> get() = ring.packets
        val startPtsMicros: Long get() = ring.startPtsMicros
        val endPtsMicros: Long get() = ring.endPtsMicros
    }

    /**
     * Wraps a packet-ring snapshot with the stream metadata a decoder needs to
     * reproduce the slice.
     */
    fun encode(
        width: Int,
        height: Int,
        codecName: String,
        extradata: ByteArray?,
        ringSnapshot: ByteArray,
    ): ByteArray? {
        if (width <= 0 || height <= 0 || codecName.isEmpty() || ringSnapshot.isEmpty()) return null
        val codecBytes = codecName.toByteArray(Charsets.UTF_8)
        if (codecBytes.size > 0xFFFF) return null
        val out = ByteArrayOutputStream(4 + 1 + 8 + 2 + codecBytes.size + 4 + (extradata?.size ?: 0) + 4 + ringSnapshot.size)
        val dos = DataOutputStream(out)
        dos.write(MAGIC)
        dos.writeByte(VERSION)
        dos.writeInt(Integer.reverseBytes(width))
        dos.writeInt(Integer.reverseBytes(height))
        // u16 小端（decode 的 u16() 读的是小端）；DataOutputStream.writeShort 是大端，得自己写。
        dos.writeByte(codecBytes.size and 0xFF)
        dos.writeByte((codecBytes.size ushr 8) and 0xFF)
        dos.write(codecBytes)
        if (extradata == null) {
            dos.writeInt(Integer.reverseBytes(-1))
        } else {
            dos.writeInt(Integer.reverseBytes(extradata.size))
            dos.write(extradata)
        }
        dos.writeInt(Integer.reverseBytes(ringSnapshot.size))
        dos.write(ringSnapshot)
        dos.flush()
        return out.toByteArray()
    }

    /** Parses a blob produced by [encode]. Returns `null` for anything malformed. */
    fun decode(bytes: ByteArray): Content? {
        if (bytes.size < 4 + 1 + 8 + 2 + 4 + 4) return null
        return try {
            var pos = 0
            fun u8(): Int = bytes[pos++].toInt() and 0xFF
            fun u32(): Int {
                val v = (u8()) or (u8() shl 8) or (u8() shl 16) or (u8() shl 24)
                return v
            }
            fun u16(): Int = (u8()) or (u8() shl 8)
            for (b in MAGIC) if (u8() != (b.toInt() and 0xFF)) return null
            if (u8() != VERSION) return null
            val width = u32()
            val height = u32()
            val codecLen = u16()
            if (codecLen <= 0 || pos + codecLen > bytes.size) return null
            val codecName = String(bytes, pos, codecLen, Charsets.UTF_8)
            pos += codecLen
            if (pos + 4 > bytes.size) return null
            val extraLen = u32()
            val extradata: ByteArray? = when {
                extraLen < 0 -> null
                else -> {
                    if (extraLen > bytes.size || pos + extraLen > bytes.size) return null
                    val e = ByteArray(extraLen)
                    System.arraycopy(bytes, pos, e, 0, extraLen)
                    pos += extraLen
                    e
                }
            }
            if (pos + 4 > bytes.size) return null
            val ringLen = u32()
            if (ringLen <= 0 || pos + ringLen > bytes.size) return null
            val ringBytes = ByteArray(ringLen)
            System.arraycopy(bytes, pos, ringBytes, 0, ringLen)
            val ring = ReplayPacketRing.parse(ringBytes) ?: return null
            if (ring.packets.isEmpty()) return null
            if (width <= 0 || height <= 0) return null
            Content(width, height, codecName, extradata, ring)
        } catch (_: Throwable) {
            null
        }
    }
}

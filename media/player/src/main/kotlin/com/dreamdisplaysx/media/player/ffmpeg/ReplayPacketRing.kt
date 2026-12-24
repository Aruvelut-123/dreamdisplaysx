package com.dreamdisplaysx.media.player.ffmpeg

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/**
 * Bounded rolling window of encoded video packets, used to make a soft display
 * reload instant without the network.
 *
 * ## What it stores and why
 *
 * The window holds the most recent compressed packets (Annex-B / length-prefixed
 * NALUs exactly as the demuxer read them) plus a few bytes of framing. Replaying
 * those packets through the same decoder reproduces the last [windowNanos] of
 * video — no container parsing, no seek, no network. That is the whole point:
 * opening an HTTP(S) URL costs hundreds of milliseconds to seconds, while
 * feeding a few hundred kilobytes into an already-warm decoder path costs one
 * decode pass.
 *
 * ## Why the window starts at a keyframe
 *
 * A decoder cannot start on an inter frame: it needs the reference picture the
 * keyframe carries. [snapshot] therefore trims any prefix before the oldest key
 * packet still inside the window. If the window holds no keyframe at all
 * (unusual, only for a pathological stream) the snapshot is refused — returning
 * an undecodable blob would make the replay path show garbage or fail silently.
 *
 * ## Size and time bounds
 *
 * - Time: packets older than [windowNanos] are dropped as new ones arrive.
 * - Memory: at most [maxBytes] are retained; the oldest packets go first.
 *
 * ## Threading
 *
 * [add] runs on the decode thread; [snapshot] runs on the client thread during
 * display unload. Both are synchronized on the ring, and the critical sections
 * are tiny (array copies only), so the decode thread never blocks on I/O.
 *
 * @param windowNanos rolling time window in nanoseconds (content time)
 * @param maxBytes hard memory ceiling in bytes
 */
internal class ReplayPacketRing(
    private val windowNanos: Long,
    private val maxBytes: Int,
) {

    /** One stored packet. */
    private class Entry(
        @JvmField val data: ByteArray,
        /** Presentation timestamp in microseconds, or [Long.MIN_VALUE] when unknown. */
        @JvmField val ptsMicros: Long,
        @JvmField val keyframe: Boolean,
    )

    private val entries = ArrayDeque<Entry>()
    private var retainedBytes = 0L

    /** Newest packet timestamp seen (micros), for diagnostics. */
    @Volatile
    var newestPtsMicros: Long = Long.MIN_VALUE
        private set

    /** Number of packets currently retained. */
    @Synchronized
    fun size(): Int = entries.size

    /** Bytes currently retained. */
    @Synchronized
    fun retainedBytes(): Long = retainedBytes

    /**
     * Appends one packet, evicting by time and then by memory budget.
     *
     * A packet with an unknown timestamp ([ptsMicros] == [Long.MIN_VALUE]) is
     * kept but never used for time-based eviction — some streams have no PTS on
     * every packet, and dropping the whole window over that would defeat the
     * feature.
     *
     * @param data packet payload copy (caller may reuse its buffer afterwards)
     * @param ptsMicros content PTS in microseconds, or [Long.MIN_VALUE]
     * @param keyframe whether the packet carries AV_PKT_FLAG_KEY
     */
    @Synchronized
    fun add(data: ByteArray, ptsMicros: Long, keyframe: Boolean) {
        if (data.isEmpty() || maxBytes <= 0 || windowNanos <= 0L) return
        if (data.size > maxBytes) return // single packet larger than the whole window: skip it
        entries.addLast(Entry(data, ptsMicros, keyframe))
        retainedBytes += data.size
        if (ptsMicros != Long.MIN_VALUE) newestPtsMicros = maxOf(newestPtsMicros, ptsMicros)
        evictLocked()
    }

    private fun evictLocked() {
        // 1) Time window: drop everything older than newest - window.
        val newest = newestPtsMicros
        if (newest != Long.MIN_VALUE) {
            val floor = newest - windowNanos / 1_000L
            while (entries.isNotEmpty()) {
                val head = entries.first()
                if (head.ptsMicros == Long.MIN_VALUE || head.ptsMicros >= floor) break
                entries.removeFirst()
                retainedBytes -= head.data.size
            }
        }
        // 2) Memory ceiling: drop oldest until under budget.
        while (entries.isNotEmpty() && retainedBytes > maxBytes) {
            val head = entries.removeFirst()
            retainedBytes -= head.data.size
        }
        // 3) Keep the window decodable: if every keyframe fell out, the remaining
        // prefix is undecodable and would only waste memory. Trim to the oldest
        // keyframe if there is one; otherwise clear everything (snapshot will
        // refuse to return an undecodable blob).
        if (entries.isNotEmpty() && entries.none { it.keyframe }) {
            entries.clear()
            retainedBytes = 0L
        }
    }

    /**
     * Serializes the decodable window into a self-contained snapshot.
     *
     * Format (little-endian, for forward compatibility with a magic + version):
     * ```
     * "DDRS"            4 bytes  magic
     * version           1 byte   (= 1)
     * flags             1 byte   reserved
     * startPtsMicros    8 bytes  PTS of the first packet (the keyframe)
     * endPtsMicros      8 bytes  PTS of the last packet (the live edge)
     * count             4 bytes  number of packets
     * then per packet:
     *   ptsMicros       8 bytes  (Long.MIN_VALUE when unknown)
     *   flags           1 byte   bit 0 = keyframe
     *   size            4 bytes
     *   payload         size bytes
     * ```
     *
     * @return the snapshot bytes, or `null` when there is no decodable window
     *   (empty, or no keyframe inside the time window)
     */
    @Synchronized
    fun snapshot(): ByteArray? {
        if (entries.isEmpty()) return null
        val keyIndex = entries.indexOfFirst { it.keyframe }
        if (keyIndex < 0) return null
        val from = keyIndex
        val count = entries.size - from
        if (count <= 0) return null

        var sizeEstimate = HEADER_BYTES
        for (i in from until entries.size) sizeEstimate += PACKET_HEADER_BYTES + entries[i].data.size

        val out = ByteArrayOutputStream(sizeEstimate)
        val dos = DataOutputStream(out)
        dos.write(MAGIC)
        dos.writeByte(VERSION)
        dos.writeByte(0)
        val first = entries[from]
        val last = entries[entries.size - 1]
        // 文档（与 parse()）的格式是 **小端**：DataOutputStream 的 writeLong/writeInt 是大端，
        // 必须 reverseBytes 才是小端，否则 serialize/parse 配对不上（parse 返回 null，回放全废）。
        dos.writeLong(java.lang.Long.reverseBytes(first.ptsMicros))
        dos.writeLong(java.lang.Long.reverseBytes(last.ptsMicros))
        dos.writeInt(Integer.reverseBytes(count))
        for (i in from until entries.size) {
            val e = entries[i]
            dos.writeLong(java.lang.Long.reverseBytes(e.ptsMicros))
            dos.writeByte(if (e.keyframe) 1 else 0)
            dos.writeInt(Integer.reverseBytes(e.data.size))
            dos.write(e.data)
        }
        dos.flush()
        return out.toByteArray()
    }

    /** Clears the window (stop / teardown). */
    @Synchronized
    fun clear() {
        entries.clear()
        retainedBytes = 0L
        newestPtsMicros = Long.MIN_VALUE
    }

    /** One packet decoded from a snapshot. */
    class StoredPacket(
        @JvmField val data: ByteArray,
        @JvmField val ptsMicros: Long,
        @JvmField val keyframe: Boolean,
    )

    /** A parsed snapshot: the packets plus the time window they span. */
    class Parsed(
        @JvmField val packets: List<StoredPacket>,
        /** PTS of the first packet (keyframe), micros. */
        @JvmField val startPtsMicros: Long,
        /** PTS of the last packet (live edge), micros. */
        @JvmField val endPtsMicros: Long,
    ) {
        /** Duration of the retained window in nanoseconds. */
        val durationNanos: Long
            get() = if (startPtsMicros == Long.MIN_VALUE || endPtsMicros == Long.MIN_VALUE) 0L
            else ((endPtsMicros - startPtsMicros).coerceAtLeast(0L)) * 1_000L
    }

    companion object {
        private val MAGIC = byteArrayOf('D'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte())
        private const val VERSION = 1
        private const val HEADER_BYTES = 4 + 1 + 1 + 8 + 8 + 4
        private const val PACKET_HEADER_BYTES = 8 + 1 + 4

        /** Default rolling window: 6 seconds covers a typical soft-unload gap. */
        const val DEFAULT_WINDOW_NANOS: Long = 6_000_000_000L

        /** Default memory ceiling: 16 MiB is a few seconds of 1080p at typical bitrates. */
        const val DEFAULT_MAX_BYTES: Int = 16 * 1024 * 1024

        /** Parses a snapshot produced by [snapshot]. Returns `null` on any malformed input. */
        fun parse(bytes: ByteArray): Parsed? {
            if (bytes.size < HEADER_BYTES) return null
            return try {
                var pos = 0
                fun u8(): Int = bytes[pos++].toInt() and 0xFF
                fun u32(): Int {
                    val v = (u8()) or (u8() shl 8) or (u8() shl 16) or (u8() shl 24)
                    return v
                }
                fun i64(): Long {
                    var v = 0L
                    for (i in 0 until 8) v = v or ((bytes[pos++].toLong() and 0xFF) shl (i * 8))
                    return v
                }
                if ((u8()) != (MAGIC[0].toInt() and 0xFF)) return null
                if ((u8()) != (MAGIC[1].toInt() and 0xFF)) return null
                if ((u8()) != (MAGIC[2].toInt() and 0xFF)) return null
                if ((u8()) != (MAGIC[3].toInt() and 0xFF)) return null
                val version = u8()
                if (version != VERSION) return null
                u8() // reserved
                val startPts = i64()
                val endPts = i64()
                val count = u32()
                if (count < 0 || count > 1_000_000) return null
                val packets = ArrayList<StoredPacket>(count)
                for (i in 0 until count) {
                    val pts = i64()
                    val flags = u8()
                    val size = u32()
                    if (size < 0 || pos + size > bytes.size) return null
                    val data = ByteArray(size)
                    System.arraycopy(bytes, pos, data, 0, size)
                    pos += size
                    packets.add(StoredPacket(data, pts, (flags and 1) != 0))
                }
                Parsed(packets, startPts, endPts)
            } catch (_: Throwable) {
                null
            }
        }
    }
}

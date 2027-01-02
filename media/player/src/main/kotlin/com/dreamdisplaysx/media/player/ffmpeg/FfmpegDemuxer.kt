/**
 * FFmpeg 解封装器（demuxer）：把 URL 里的压缩码流读出来交给 [AndroidMediaCodecHwSolver]。
 *
 * ## 为什么需要这个类
 *
 * libvlc 会自己完成「解封装 + 解码 + 渲染」，所以现有播放路径不需要解封装器。
 * 但 MediaCodec 硬解走的是另一条路：FFmpeg 的 `h264_mediacodec` / `hevc_mediacodec`
 * 只负责**解码**，它需要调用方把 annex-B/AVCC 码流包喂进来。
 * 本类就是补上「URL → 压缩包」这一段：`avformat_open_input` 打开输入，
 * `av_find_best_stream` 选视频流，`av_read_frame` 循环读包，只把视频流的包交给解码器。
 *
 * ## 设计约束
 *
 * 1. **不引用任何 `android.*` 类**。全程走 JavaCPP 的 FFmpeg JNI 绑定，
 *    在 Pojav / Zalith 这类「桌面 OpenJDK、无 android.jar」的游戏 JVM 上同样可用。
 * 2. **桌面端永不进入**。入口由 [FfmpegMediaCodecBridge.isAvailable] 把关。
 * 3. **失败可回退、不抛异常穿透**。所有 FFmpeg 调用都检查返回码，失败写入 [lastError]，
 *    由上层决定是否退回 libvlc 路径。
 * 4. **网络选项**：Bilibili 等 CDN 需要 Referer/User-Agent，通过 `av_dict_set` 在
 *    `avformat_open_input` 时传入（FFmpeg 的 `headers` / `user_agent` 选项）。
 *
 * 生命周期：`open()` → 反复 `readVideoPacket()` → `close()`。非线程安全，
 * 调用方（解码线程）需保证串行。
 */
package com.dreamdisplaysx.media.player.ffmpeg

import com.dreamdisplaysx.util.log.DreamLog
import org.bytedeco.ffmpeg.avcodec.AVCodecParameters
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avformat.AVIOInterruptCB
import org.bytedeco.ffmpeg.avformat.AVStream
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.ffmpeg.global.avformat
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.Pointer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 单个输入源的解封装会话。
 *
 * @param url 视频源 URL（可为直链或 HLS/DASH 清单）
 * @param referer 可选 Referer，CDN 防盗链需要
 * @param userAgent 可选 User-Agent
 * @param audioOnly true 表示这是「只有音频」的输入（DASH 分离源的音频一半）。
 *   此时没有视频流是正常的，[open] 不再因此失败，[videoStreamIndex] 保持 -1。
 */
internal class FfmpegDemuxer(
    private val url: String,
    private val referer: String? = null,
    private val userAgent: String? = null,
    private val audioOnly: Boolean = false,
) : AutoCloseable {

    private val logger = DreamLog.of("FfmpegDemuxer")

    private val opened = AtomicBoolean(false)

    private val aborted = AtomicBoolean(false)

    @Volatile
    private var abortToken: Long = 0L

    /** 是否已收到中止请求。 */
    val isAborted: Boolean get() = aborted.get()

    /** 请求中止当前正在阻塞的 FFmpeg I/O（线程安全、非阻塞）。 */
    fun requestAbort() {
        aborted.set(true)
    }

    private fun releaseAbortToken() {
        val tok = abortToken
        abortToken = 0L
        FfmpegAbortRegistry.unregister(tok)
    }

    /** FFmpeg 输入上下文；`close()` 时用 `avformat_close_input` 释放。 */
    private var fmtCtx: AVFormatContext? = null

    /** 视频流下标（`av_find_best_stream` 的结果）。 */
    private var videoStreamIndex: Int = -1

    /** 音频流下标；-1 表示该源没有音频（或调用方没要音频）。 */
    @Volatile
    var audioStreamIndex: Int = -1
        private set

    /** 音频编码 ID；仅在 [audioStreamIndex] >= 0 时有效。 */
    @Volatile
    var audioCodecId: Int = avcodec.AV_CODEC_ID_NONE
        private set

    /** 音频流的 codecpar，供 [FfmpegAudioDecoder] 打开解码器。 */
    @Volatile
    var audioCodecParameters: AVCodecParameters? = null
        private set

    /** 音频流时间基分子/分母，用于把音频 PTS 换算成微秒。 */
    private var audioTbNum: Int = 1
    private var audioTbDen: Int = 1

    /** 复用的读包缓冲。 */
    private var packet: AVPacket? = null

    /** 复用的包视图直存缓冲与中转数组，避免每包 allocateDirect + ByteArray 分配。 */
    private var packetDirectBuf: ByteBuffer? = null
    private var packetScratchBytes: ByteArray = ByteArray(0)

    /** 最近一次失败原因，供诊断。 */
    @Volatile
    var lastError: String = ""
        private set

    /** 视频编码 ID（`AV_CODEC_ID_H264` 等）；用于决定用哪个 mediacodec 解码器。 */
    @Volatile
    var videoCodecId: Int = avcodec.AV_CODEC_ID_NONE
        private set

    @Volatile
    var videoWidth: Int = 0
        private set

    @Volatile
    var videoHeight: Int = 0
        private set

    /** 时长（微秒）；<= 0 表示未知/直播。 */
    @Volatile
    var durationMicros: Long = 0L
        private set

    /** 视频流时间基分子/分母，用于把 PTS 换算成微秒。 */
    private var tbNum: Int = 1
    private var tbDen: Int = 1

    val isOpen: Boolean get() = opened.get()

    /**
     * 打开输入并定位视频流。
     *
     * @return true 表示已就绪，可以调用 [readVideoPacket]
     */
    fun open(): Boolean {
        if (opened.get()) return true
        if (url.isBlank()) {
            lastError = "blank url"
            return false
        }
        if (aborted.get()) {
            lastError = "aborted"
            return false
        }
        // The gate is "is any FFmpeg runtime loaded", NOT "is the MediaCodec
        // bridge available". Demuxing needs only the container/network layer, and
        // the desktop build has no MediaCodec at all — gating on it made
        // `open()` fail unconditionally off Android, so the audio path could
        // never be reached there. Hardware decoding is still gated where it
        // belongs, in AndroidMediaCodecHwSolver.open(): it refuses a hardware
        // decoder when this bridge is absent, and lets the software rung run.
        if (!FfmpegNatives.install()) {
            lastError = "FFmpeg runtime unavailable (not downloaded for this platform)"
            return false
        }
        return try {
            val ctx = avformat.avformat_alloc_context()
                ?: run {
                    lastError = "avformat_alloc_context returned null"
                    return false
                }
            val token = FfmpegAbortRegistry.register(aborted)
            abortToken = token
            val icb = ctx.interrupt_callback()
            icb.callback(sharedInterruptCallback)
            icb.opaque(OpaqueTokenPointer(token))

            // CDN 防盗链 + 清单协议白名单：两者都由 FfmpegNetworkPolicy 给出，理由见该类注释。
            // 白名单这条漏了，HLS/DASH 会在 demuxer 打开第一个分片时报
            // "Protocol not on whitelist 'file,crypto,data'"，而直链文件照常能播——
            // 症状是"某些链接黑屏"，没有任何异常指向真正的原因。
            val opts = AVDictionary()
            for ((key, value) in FfmpegNetworkPolicy.optionsFor(url, referer, userAgent)) {
                avutil.av_dict_set(opts, key, value, 0)
            }
            // 降低起播延迟：只探测有限字节数做流信息分析。
            for ((key, value) in FfmpegNetworkPolicy.PROBE_OPTIONS) {
                avutil.av_dict_set(opts, key, value, 0)
            }
            // 网络读写超时，防止挂起连接无限期阻塞。
            for ((key, value) in FfmpegNetworkPolicy.ioOptionsFor(url)) {
                avutil.av_dict_set(opts, key, value, 0)
            }
            // HTTP/HTTPS 中途断线自动续传（不设 reconnect_on_network_error，保证死节点快速切换备用 URL）。
            for ((key, value) in FfmpegNetworkPolicy.reconnectOptionsFor(url)) {
                avutil.av_dict_set(opts, key, value, 0)
            }

            val orc = avformat.avformat_open_input(ctx, url, null, opts)
            avutil.av_dict_free(opts)
            if (orc < 0) {
                lastError = if (aborted.get()) "aborted" else "avformat_open_input failed: ${ffErr(orc)}"
                if (!ctx.isNull) avformat.avformat_close_input(ctx)
                releaseAbortToken()
                return false
            }

            val irc = avformat.avformat_find_stream_info(ctx, null as AVDictionary?)
            if (irc < 0) {
                lastError = if (aborted.get()) "aborted" else "avformat_find_stream_info failed: ${ffErr(irc)}"
                avformat.avformat_close_input(ctx)
                releaseAbortToken()
                return false
            }

            val vsIdx = avformat.av_find_best_stream(
                ctx, avutil.AVMEDIA_TYPE_VIDEO, -1, -1, null as org.bytedeco.ffmpeg.avcodec.AVCodec?, 0,
            )
            if (vsIdx >= 0) {
                val vStream: AVStream = ctx.streams(vsIdx)
                    ?: run {
                        lastError = "null AVStream at index $vsIdx"
                        avformat.avformat_close_input(ctx)
                        releaseAbortToken()
                        return false
                    }
                val vPar: AVCodecParameters = vStream.codecpar()
                    ?: run {
                        lastError = "null codecpar for video stream"
                        avformat.avformat_close_input(ctx)
                        releaseAbortToken()
                        return false
                    }

                videoStreamIndex = vsIdx
                videoCodecId = vPar.codec_id()
                videoWidth = vPar.width()
                videoHeight = vPar.height()
                // 时间基：PTS × num / den = 秒；× 1e6 得微秒。
                tbNum = vStream.time_base().num()
                tbDen = vStream.time_base().den()
            } else if (audioOnly) {
                // 纯音频输入（DASH 分离源的音频一半）：没有视频流是正常的。
                // videoStreamIndex 保持 -1，readVideoPacket() 不会被调用，读包走 readPacket()。
                videoStreamIndex = -1
                videoCodecId = avcodec.AV_CODEC_ID_NONE
                videoWidth = 0
                videoHeight = 0
                tbNum = 1
                tbDen = 1
            } else {
                lastError = "no video stream (av_find_best_stream=${ffErr(vsIdx)})"
                avformat.avformat_close_input(ctx)
                releaseAbortToken()
                return false
            }

            durationMicros = if (ctx.duration() != avutil.AV_NOPTS_VALUE) ctx.duration() else 0L
            // 音频流：找不到不是错误。DASH 音视频分离的源里，视频这一半本来就没有音频；
            // 纯视频源也合法，调用方按 audioStreamIndex < 0 跳过音频即可。
            // 这里必须显式传 ctx：`fmtCtx` 要到函数末尾才赋值，此时走 switchAudioStream()
            // 会读到 null 而直接 return false——那会让每个源的音频流都定位失败。
            locateAudioStream(ctx, -1)

            packet = avcodec.av_packet_alloc()
                ?: run {
                    lastError = "av_packet_alloc returned null"
                    avformat.avformat_close_input(ctx)
                    releaseAbortToken()
                    return false
                }
            fmtCtx = ctx
            opened.set(true)
            logger.info(
                "demuxer opened: codec={} {}x{} tb={}/{} duration={}us streams={}",
                codecName(videoCodecId), videoWidth, videoHeight, tbNum, tbDen, durationMicros, ctx.nb_streams(),
            )
            true
        } catch (t: Throwable) {
            lastError = "open threw ${t::class.simpleName}: ${t.message}"
            logger.error("open($url) failed: ${t.message}")
            close()
            false
        }
    }

    /**
     * 读下一个视频包。
     *
     * 非视频流（音频/字幕）的包会被内部丢弃并 `unref`，调用方只会看到视频包。
     * 注意：返回 [Result.PACKET_READY] 时，包数据位于 [packetBytes] / [packetSize]，
     * 调用方需在下次调用前取走（内部缓冲会在下次读取时被 `unref` 覆盖）。
     */
    fun readVideoPacket(): Result {
        val ctx = fmtCtx
        val p = packet
        if (aborted.get() || !opened.get() || ctx == null || p == null) return Result.NOT_OPEN
        return try {
            // 循环读到视频包为止；跳过的音频/字幕包必须 unref，否则泄漏 packet 缓冲。
            while (true) {
                if (aborted.get()) return Result.NOT_OPEN
                avcodec.av_packet_unref(p)
                val rrc = avformat.av_read_frame(ctx, p)
                if (rrc < 0) {
                    return when {
                        // Must precede AVERROR_EOF: tls_mbedtls maps AVERROR_EXIT to 0 -> AVERROR_EOF.
                        aborted.get() || rrc == AVERROR_EXIT_VALUE -> Result.NOT_OPEN
                        // AVERROR_EOF 是正常流结束（宏，不是函数）。
                        rrc == AVERROR_EOF_VALUE -> Result.EOF
                        else -> {
                            lastError = "av_read_frame failed: ${ffErr(rrc)}"
                            Result.ERROR
                        }
                    }
                }
                if (p.stream_index() != videoStreamIndex) {
                    avcodec.av_packet_unref(p)
                    continue
                }
                return Result.PACKET_READY
            }
            @Suppress("UNREACHABLE_CODE")
            Result.ERROR
        } catch (t: Throwable) {
            lastError = "readVideoPacket threw ${t::class.simpleName}: ${t.message}"
            logger.error("readVideoPacket failed: ${t.message}")
            Result.ERROR
        }
    }

    /**
     * 读下一个包，视频和音频都会交给调用方。
     *
     * 这是音频接入后的读取入口：[Result.PACKET_READY] 表示当前包属于视频流，
     * [Result.AUDIO_PACKET_READY] 表示属于音频流，两者都用同一个 [packet] 缓冲，
     * 因此**必须在下一次读取前处理完**。字幕/数据流仍然被内部丢弃。
     *
     * 只调用 [readVideoPacket] 的旧路径行为不变（音频包依旧被跳过）。
     */
    fun readPacket(): Result {
        val ctx = fmtCtx
        val p = packet
        if (aborted.get() || !opened.get() || ctx == null || p == null) return Result.NOT_OPEN
        return try {
            // 循环而不是递归：连续遇到字幕/数据包时递归会堆栈增长，而直播源里
            // 这类包可能很密集。
            while (true) {
                if (aborted.get()) return Result.NOT_OPEN
                avcodec.av_packet_unref(p)
                val rrc = avformat.av_read_frame(ctx, p)
                if (rrc < 0) {
                    return when {
                        // Must precede AVERROR_EOF: tls_mbedtls maps AVERROR_EXIT to 0 -> AVERROR_EOF.
                        aborted.get() || rrc == AVERROR_EXIT_VALUE -> Result.NOT_OPEN
                        rrc == AVERROR_EOF_VALUE -> Result.EOF
                        else -> {
                            lastError = "av_read_frame failed: ${ffErr(rrc)}"
                            Result.ERROR
                        }
                    }
                }
                val idx = p.stream_index()
                val aIdx = audioStreamIndex
                when (PacketRoutePolicy.classify(idx, videoStreamIndex, aIdx)) {
                    PacketRoutePolicy.Route.VIDEO -> return Result.PACKET_READY
                    PacketRoutePolicy.Route.AUDIO -> return Result.AUDIO_PACKET_READY
                    PacketRoutePolicy.Route.SKIP -> continue
                }
            }
            @Suppress("UNREACHABLE_CODE")
            Result.ERROR
        } catch (t: Throwable) {
            lastError = "readPacket threw ${t::class.simpleName}: ${t.message}"
            logger.error("readPacket failed: ${t.message}")
            Result.ERROR
        }
    }

    /** 当前包的压缩数据视图（position=0, limit=size）。仅在 [Result.PACKET_READY] 后有效。 */
    fun packetView(): ByteBuffer? {
        val p = packet ?: return null
        val size = p.size()
        if (size <= 0) return null
        val ptr: BytePointer = p.data()
        if (ptr.isNull) return null
        // 复用按需扩容的 direct ByteBuffer 与中转数组，避免每帧视频包都产生 native/heap 分配。
        if (packetScratchBytes.size < size) {
            packetScratchBytes = ByteArray(size)
        }
        ptr.get(packetScratchBytes, 0, size)
        var out = packetDirectBuf
        if (out == null || out.capacity() < size) {
            out = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
            packetDirectBuf = out
        }
        out.clear()
        out.put(packetScratchBytes, 0, size)
        out.flip()
        return out
    }

    /** 当前包的大小（字节）。 */
    fun packetSize(): Int = packet?.size() ?: 0

    /**
     * 当前包的原始 `AVPacket`，供音频解码器直接 `avcodec_send_packet`。
     *
     * 为什么不复用 [packetView]：那个方法把包内容拷进一个新的 direct
     * `ByteBuffer`，对视频是必要的（解码器 API 要缓冲区），但音频解码器接受
     * `AVPacket` 本身，再拷一次纯属浪费——一个 4 分钟的 AAC 音轨有几千个包，
     * 每个包都是一次 native→Java 的内存复制。
     *
     * **所有权不变**：返回的指针仍归 demuxer 所有，下次 [readVideoPacket] /
     * [readPacket] 会 `unref` 并覆盖它。调用方必须在本次迭代内用完，不能缓存。
     */
    fun rawPacket(): AVPacket? = packet

    /** 当前包的 PTS 换算成微秒；未知返回 [AV_NOPTS_VALUE]。 */
    fun packetPtsMicros(): Long {
        val p = packet ?: return AV_NOPTS_VALUE
        val pts = p.pts()
        if (pts == AV_NOPTS_VALUE_LONG) return AV_NOPTS_VALUE
        if (tbDen <= 0) return AV_NOPTS_VALUE
        return pts * tbNum * 1_000_000L / tbDen
    }

    /**
     * 把读取位置移动到 [timeMicros]。
     *
     * 用 `av_seek_frame` 定位到目标时刻之前的最近关键帧（[avformat.AVSEEK_FLAG_BACKWARD]），
     * 因此调用方应预期实际起点略早于请求位置，需要靠 PTS 判断「到哪儿才该开始显示」。
     *
     * 必须在 [open] 之后、解码开始之前调用。**调用方负责 flush 解码器**：seek 之后
     * 解码器里残留的是旧位置的帧，不 flush 会先吐出几帧上一个位置的画面。
     *
     * @param timeMicros 目标时刻（微秒），按内容时间轴
     * @return true 表示已定位
     */
    fun seekTo(timeMicros: Long): Boolean {
        val ctx = fmtCtx
        if (!opened.get() || ctx == null) {
            lastError = "seek before open"
            return false
        }
        if (timeMicros < 0L) return true // 0 之前无意义，当作从头开始
        // 有视频就用视频流定位（这才是调用方真正要对齐的那条时间轴）；
        // 纯音频输入（DASH 分离源的音频一半）没有视频流，退回音频流 + 音频时间基，
        // 否则音频轨永远无法 seek，换轨后就只能从头播。
        val useVideo = videoStreamIndex >= 0
        val streamIdx = if (useVideo) videoStreamIndex else audioStreamIndex
        val num = if (useVideo) tbNum else audioTbNum
        val den = if (useVideo) tbDen else audioTbDen
        if (streamIdx < 0) {
            lastError = "seek: no seekable stream"
            return false
        }
        if (num <= 0 || den <= 0) {
            lastError = "seek: invalid time base $num/$den"
            return false
        }
        return try {
            // av_seek_frame 的时间戳单位是「该流的时间基」，不是微秒。
            val target = timeMicros * den / (num * 1_000_000L)
            val rc = avformat.av_seek_frame(
                ctx, streamIdx, target, avformat.AVSEEK_FLAG_BACKWARD,
            )
            if (rc < 0) {
                lastError = if (aborted.get()) "aborted" else "av_seek_frame failed: ${ffErr(rc)}"
                if (!aborted.get()) logger.warn("seekTo($timeMicros) failed: $lastError")
                return false
            }
            // 丢掉 seek 之后流内部的遗留状态（未读完的包等）。
            packet?.let { avcodec.av_packet_unref(it) }
            true
        } catch (t: Throwable) {
            lastError = "seekTo threw ${t::class.simpleName}: ${t.message}"
            logger.error("seekTo($timeMicros) failed: ${t.message}")
            false
        }
    }

    /** 视频流的 AVCC extradata（H.264 的 SPS/PPS、H.265 的 VPS/SPS/PPS），MediaCodec 需要。 */
    fun videoExtradata(): ByteArray? {
        val ctx = fmtCtx ?: return null
        val idx = videoStreamIndex
        if (idx < 0) return null
        val stream = ctx.streams(idx) ?: return null
        val par = stream.codecpar() ?: return null
        val size = par.extradata_size()
        if (size <= 0) return null
        val ptr: BytePointer = par.extradata() ?: return null
        if (ptr.isNull) return null
        val out = ByteArray(size)
        ptr.get(out, 0, size)
        return out
    }

    /** 释放全部 native 资源。可重复调用。 */
    override fun close() {
        aborted.set(true)
        if (!opened.getAndSet(false) && fmtCtx == null) {
            releaseAbortToken()
            return
        }
        runCatching {
            packet?.let { avcodec.av_packet_free(it) }
            fmtCtx?.let { avformat.avformat_close_input(it) }
        }.onFailure { logger.warn("close() partially failed: ${it.message}") }
        packet = null
        packetDirectBuf = null
        packetScratchBytes = ByteArray(0)
        fmtCtx = null
        videoStreamIndex = -1
        clearAudioStream()
        releaseAbortToken()
    }

    /**
     * 定位音频流并记住其 codecpar / 时间基。
     *
     * @param ctx 已打开的输入上下文（[open] 期间 `fmtCtx` 还没赋值，所以必须显式传）
     * @param trackIndex 第几条音频流（0 起，指音频流的序号而不是 `AVStream` 的绝对下标）；
     *   负数表示「自动挑默认那条」
     */
    private fun locateAudioStream(ctx: AVFormatContext, trackIndex: Int) {
        val wanted = if (trackIndex < 0) -1 else absoluteAudioStreamIndex(ctx, trackIndex)
        if (trackIndex >= 0 && wanted < 0) {
            clearAudioStream()
            lastError = "no audio track #$trackIndex (input has ${audioTrackCount(ctx)})"
            return
        }
        val idx = avformat.av_find_best_stream(
            ctx, avutil.AVMEDIA_TYPE_AUDIO, wanted, -1, null as org.bytedeco.ffmpeg.avcodec.AVCodec?, 0,
        )
        if (idx < 0) {
            // 找不到不算失败：DASH 音视频分离的源里，视频这一半本来就没有音频；
            // 纯视频源也合法。调用方按 audioStreamIndex < 0 跳过音频即可。
            clearAudioStream()
            logger.debug("no audio stream in input (av_find_best_stream={})", ffErr(idx))
            return
        }
        val stream: AVStream = ctx.streams(idx) ?: run { clearAudioStream(); return }
        val par: AVCodecParameters = stream.codecpar() ?: run { clearAudioStream(); return }
        audioStreamIndex = idx
        audioCodecId = par.codec_id()
        audioCodecParameters = par
        audioTbNum = stream.time_base().num()
        audioTbDen = stream.time_base().den()
        logger.info(
            "demuxer located audio track={} index={} codec={} {}Hz/{}ch tb={}/{}",
            trackIndex, idx, codecName(audioCodecId), par.sample_rate(), par.ch_layout().nb_channels(),
            audioTbNum, audioTbDen,
        )
    }

    /**
     * 在已打开的输入里改用第 [trackIndex] 条音频流（多音轨容器的换轨）。
     *
     * 单容器多音轨（MP4 内嵌多语言）走这条；DASH 那种「视频 URL + 音频 URL」的分离源
     * 不是同一个容器，换轨必须新开一个 [FfmpegDemuxer]，见 `FfmpegSession.restartAudio`。
     *
     * @param trackIndex 第几条音频流（0 起）；负数表示清空音频
     * @return false 表示该序号不存在；此时解封装器仍然可用，但音频被清空
     */
    fun switchAudioStream(trackIndex: Int): Boolean {
        val ctx = fmtCtx ?: run {
            lastError = "switchAudioStream before open"
            return false
        }
        if (trackIndex < 0) {
            clearAudioStream()
            return true
        }
        locateAudioStream(ctx, trackIndex)
        // locateAudioStream 找不到时会把 audioStreamIndex 置 -1；那条路径要如实报告失败，
        // 否则上层以为换过去了，实际是静音。
        return audioStreamIndex >= 0
    }

    /** 本输入里有几条音频流（换轨前用它校验序号是否合法）。 */
    fun audioTrackCount(): Int = fmtCtx?.let { audioTrackCount(it) } ?: 0

    /** [ctx] 里音频流的条数。 */
    private fun audioTrackCount(ctx: AVFormatContext): Int {
        var n = 0
        for (i in 0 until ctx.nb_streams()) {
            val st = ctx.streams(i) ?: continue
            val par = st.codecpar() ?: continue
            if (par.codec_type() == avutil.AVMEDIA_TYPE_AUDIO) n++
        }
        return n
    }

    /** 第 [trackIndex] 条音频流的绝对 `AVStream` 下标；不存在返回 -1。 */
    private fun absoluteAudioStreamIndex(ctx: AVFormatContext, trackIndex: Int): Int {
        var n = 0
        for (i in 0 until ctx.nb_streams()) {
            val st = ctx.streams(i) ?: continue
            val par = st.codecpar() ?: continue
            if (par.codec_type() != avutil.AVMEDIA_TYPE_AUDIO) continue
            if (n == trackIndex) return i
            n++
        }
        return -1
    }

    /** 清空音频流信息（[close] 与找不到流时共用）。 */
    private fun clearAudioStream() {
        audioStreamIndex = -1
        audioCodecId = avcodec.AV_CODEC_ID_NONE
        audioCodecParameters = null
        audioTbNum = 1
        audioTbDen = 1
    }


    /** 音频流的 PTS 换算成微秒；未知返回 [AV_NOPTS_VALUE]。 */
    fun packetAudioPtsMicros(): Long {
        val p = packet ?: return AV_NOPTS_VALUE
        val pts = p.pts()
        if (pts == AV_NOPTS_VALUE_LONG) return AV_NOPTS_VALUE
        if (audioTbDen <= 0) return AV_NOPTS_VALUE
        return pts * audioTbNum * 1_000_000L / audioTbDen
    }

    /** 单次 [readVideoPacket] / [readPacket] 的结果。 */
    enum class Result {
        /** 一个视频包已就绪（用 [packetView] / [packetSize] / [packetPtsMicros] 取值）。 */
        PACKET_READY,

        /** 一个音频包已就绪（音频消费方用 [packetAudioPtsMicros] 取时间）。 */
        AUDIO_PACKET_READY,

        /** 流结束。 */
        EOF,

        /** 读取失败，原因见 [lastError]。 */
        ERROR,

        /** 尚未 [open] 或已关闭。 */
        NOT_OPEN,
    }

    companion object {
        /** FFmpeg 的 AV_NOPTS_VALUE（int64 版）。 */
        const val AV_NOPTS_VALUE_LONG: Long = Long.MIN_VALUE

        /** 微秒 PTS 的「未知」哨兵。 */
        const val AV_NOPTS_VALUE: Long = Long.MIN_VALUE

        /**
         * `AVERROR_EOF` 的值。
         *
         * JavaCPP 把 avutil 里的 `AVERROR_*` 生成为**函数**而非常量（如 `AVERROR_EOF()`），
         * 但 `av_read_frame` 的返回值需要与它比较；每次调用函数比较即可，这里缓存其值
         * 以避免循环中反复跨界调用。
         */
        private val AVERROR_EOF_VALUE: Int by lazy { avutil.AVERROR_EOF() }

        private val AVERROR_EXIT_VALUE: Int by lazy { avutil.AVERROR_EXIT() }

        /** Non-owning pointer wrapper carrying a 31-bit registry token through `void*`. */
        private class OpaqueTokenPointer(token: Long) : Pointer() {
            init {
                address = token
            }
        }

        /**
         * Shared process-wide `AVIOInterruptCB` callback.
         *
         * JavaCPP exposes only 10 static trampoline slots for `Callback_Pointer`, so all
         * demuxers share this single rooted instance and identify themselves via `opaque`.
         * `opaque` MUST stay nullable (`Pointer?`) so Kotlin never emits a null check that
         * could throw across the C stack and abort the JVM.
         */
        private val sharedInterruptCallback: AVIOInterruptCB.Callback_Pointer by lazy {
            object : AVIOInterruptCB.Callback_Pointer() {
                override fun call(opaque: Pointer?): Int {
                    return try {
                        val token = opaque?.address() ?: 0L
                        if (FfmpegAbortRegistry.isAborted(token)) 1 else 0
                    } catch (_: Throwable) {
                        0
                    }
                }
            }
        }

        /** 把 FFmpeg 负错误码渲染为可读字符串。 */
        private fun ffErr(rc: Int): String {
            val name = when (rc) {
                avutil.AVERROR_EAGAIN() -> "EAGAIN"
                avutil.AVERROR_EOF() -> "EOF"
                AVERROR_EXIT_VALUE -> "EXIT"
                avutil.AVERROR_EINVAL() -> "EINVAL"
                avutil.AVERROR_ENOMEM() -> "ENOMEM"
                else -> null
            }
            return if (name != null) "$name($rc)" else "rc=$rc"
        }

        /** 编码 ID → 可读名。 */
        fun codecName(id: Int): String = when (id) {
            avcodec.AV_CODEC_ID_H264 -> "h264"
            avcodec.AV_CODEC_ID_HEVC -> "hevc"
            avcodec.AV_CODEC_ID_VP8 -> "vp8"
            avcodec.AV_CODEC_ID_VP9 -> "vp9"
            avcodec.AV_CODEC_ID_AV1 -> "av1"
            avcodec.AV_CODEC_ID_MPEG4 -> "mpeg4"
            avcodec.AV_CODEC_ID_NONE -> "none"
            else -> "id=$id"
        }
    }
}

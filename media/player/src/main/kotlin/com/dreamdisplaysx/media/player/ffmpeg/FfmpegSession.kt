package com.dreamdisplaysx.media.player.ffmpeg

import com.dreamdisplaysx.api.media.model.FramePixelFormat
import com.dreamdisplaysx.api.media.player.FrameUploaderFactory
import com.dreamdisplaysx.api.media.player.GpuTextureRef
import com.dreamdisplaysx.api.media.stream.model.MediaStream
import com.dreamdisplaysx.api.security.policy.MediaHosts
import com.dreamdisplaysx.media.player.cdn.CdnSpeedProbe
import com.dreamdisplaysx.media.player.diagnostics.MediaDiagnostics
import com.dreamdisplaysx.media.player.managers.WarmTrack
import com.dreamdisplaysx.media.player.pipeline.FrameSurface
import com.dreamdisplaysx.media.player.pipeline.PlaybackClock
import com.dreamdisplaysx.media.player.session.PlaybackSession
import com.dreamdisplaysx.media.player.stream.ActiveStreams
import com.dreamdisplaysx.media.runtime.security.MediaHostGuard
import com.dreamdisplaysx.util.log.DreamLog
import org.bytedeco.ffmpeg.global.avcodec
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * FFmpeg 播放会话：解封装 → 解码 → 发布帧，把 [FfmpegDemuxer] 与
 * [AndroidMediaCodecHwSolver] 串成一条完整的 [PlaybackSession]。
 *
 * ## 它负责什么
 *
 * 视频：解封装走 [FfmpegDemuxer]，解码后端由 [FfmpegHwBackendPolicy] 选（硬解失败
 * 经 [FfmpegCodecScheduler.reportFailure] 降级到同编码的软解），成品是打包 BGRA，经
 * [FrameSurface] 交给渲染线程。
 *
 * 音频：本会话也承载音频（[FfmpegAudioDecoder] → [FfmpegAudioOutput]），并负责主时钟。
 * DASH 那种「视频 URL + 音频 URL」分离的源会再开一个纯音频 [FfmpegDemuxer]，
 * 由独立线程读取，见 [resolveAudioSource] / [startAudioThread]。
 *
 * ## 线程模型
 *
 * 与 [PlaybackSession] 的约定一致：渲染线程那一半（[textureFilled] / [updateFrame] /
 * [clearFrame]）只在渲染线程调用；[start] / [stop] 等在控制线程调用；视频解码循环与
 * 独立音频循环各跑一条线程，分别独占自己的 [FfmpegDemuxer]（不同实例互不共享
 * native 上下文，因此可以并行）。
 *
 * ## 现在的完成度（不要高估）
 *
 * 起播、循环解码、把帧交给渲染、seek 重新打开、换音轨、卸载/重现缓存与回放→直播桥接、
 * 停止与释放、以及质量切换的并行预热通道（[hasIncoming] \/ [updateIncomingFrame] \/ [promoteIncoming]）
 * 都已实现。仍是保守简化的地方：
 *  - [suspend] / [resume] 是「关掉再重开」，不保留 native 资源
 *  - 回放→直播桥接先停回放再起直播（画面不衔接），还没有并行预热通道
 */
internal class FfmpegSession(
    private val debugLabel: String,
    private val clock: PlaybackClock,

    /** 运行渲染线程（GL）清理工作。 */
    private val renderExecutor: com.dreamdisplaysx.api.media.player.RenderExecutor,

    /** 创建 GPU 帧上传器。 */
    private val uploaderFactory: FrameUploaderFactory,

    /** 配置里的硬解开关，透传给 [FfmpegCodecScheduler.selectBackend]。 */
    private val useHwAccel: Boolean,

    /** 会话结束（正常 EOF 或不可恢复错误）时通知上层。 */
    private val onStreamEnd: (stderr: String, normalEos: Boolean) -> Unit = { _, _ -> },

    /**
     * 可选的空间化 / 均衡处理阶段，透传给 [FfmpegAudioOutput]。
     *
     * 由 [MediaPlayer] 注入（与 libvlc 会话共用同一个 stage 实例）；为 null 时
     * 音频输出只做音量缩放，保持普通立体声。
     */
    private val dspStage: com.dreamdisplaysx.api.media.audio.service.AudioDspStage? = null,
) : PlaybackSession {

    /** 后端标识。宿主代码若需要区分后端，查这个名字而不是做 `is` 判断。 */
    override val backendName: String = "ffmpeg"

    private val logger = DreamLog.of("FfmpegSession")

    // ── 帧发布 ──────────────────────────────────────────────────────────────

    /**
     * 帧上传面。像素格式固定 BGRA32：解码器已经把硬解 surface 拷回系统内存并用
     * `sws_scale` 打包成 BGRA。
     */
    @Volatile
    private var surface = FrameSurface(debugLabel, uploaderFactory, FramePixelFormat.BGRA32)

    /**
     * 质量切换的**预热通道**上传面。
     *
     * 预热通道在 live 通路继续解码/渲染的同时，用一组独立的解封装器 + 解码器 +
     * 线程解出新分辨率的帧。它的帧只进这个 surface；渲染线程拿到第一帧后
     * （[updateIncomingFrame] 返回 true）调用 [promoteIncoming]，两边状态立刻对调，
     * 画面在新分辨率上无缝接管，中间不黑屏、不停顿。
     *
     * 只在渲染线程（[updateIncomingFrame]）与预热线程（[deliverIncomingFrame]）之间
     * 通过 [FrameSurface] 自己的锁交互，与 live 的 [surface] 互不影响。
     */
    @Volatile
    private var incomingSurface =
        FrameSurface("$debugLabel-incoming", uploaderFactory, FramePixelFormat.BGRA32)

    /** 预热通道的解封装器；null 表示没有预热在进行。 */
    @Volatile
    private var incomingDemuxer: FfmpegDemuxer? = null

    /** 预热通道的解码器；null 表示没有预热在进行。 */
    @Volatile
    private var incomingSolver: AndroidMediaCodecHwSolver? = null

    /** 预热通道的解码线程。 */
    @Volatile
    private var incomingThread: Thread? = null

    /** 预热通道对应的流集合 \/ 质量档 \/ 起播偏移（提升为 live 时要接管过去）。 */
    @Volatile
    private var incomingStreamSet: ActiveStreams? = null
    @Volatile
    private var incomingQuality: Int = 0

    /** 预热通道的纹理尺寸；由 [updateIncomingFrame] 采纳（渲染线程给的 pending 纹理尺寸）。 */
    @Volatile
    private var incomingExpectedW: Int = 0
    @Volatile
    private var incomingExpectedH: Int = 0

    /** 预热通道是否还在运行（有 frame 在产）。[promoteIncoming] 或在启用新预热时置 false。 */
    @Volatile
    private var incomingActive: Boolean = false

    /** 预热通道被取消 \/ 提升之后的判决位，阻止过期线程继续交付。 */
    private val incomingAborted = AtomicBoolean(true)

    /** 预热通道的不可变快照元数据（供渲染线程安全读取，不触碰原生 demuxer）。 */
    @Volatile
    private var incomingSnapshotMeta: VideoSnapshotMeta? = null

    /** 预热通道对应的线程租约。 */
    @Volatile
    private var incomingLease: NativeWorkerLease? = null

    /** 预热通道是否已经交付过至少一帧（决定它是否可被提升）。 */
    @Volatile
    private var incomingHasFrame: Boolean = false

    /** 渲染线程看到的纹理尺寸；由 [updateFrame] 采纳，帧发布时按它缩放。 */
    @Volatile
    private var expectedW = 0
    @Volatile
    private var expectedH = 0

    /** 每交付一帧就更新，看门狗用它判断是否卡死。 */
    private val lastFrame = AtomicLong(0L)
    override val lastFrameNanos: AtomicLong get() = lastFrame

    // ── 交付帧率诊断 ────────────────────────────────────────────────────────

    @Volatile
    private var fpsFrames = 0L
    @Volatile
    private var fpsWindowStartNanos = 0L
    @Volatile
    private var fpsValue = 0.0
    override val currentVideoFps: Double get() = fpsValue

    @Volatile
    private var lastFrameGapNanos = 0L
    @Volatile
    private var gapMinMs = 0L
    @Volatile
    private var gapMaxMs = 0L
    @Volatile
    private var gapSumMs = 0L
    @Volatile
    private var gapCount = 0L

    override fun frameIntervalInfo(): String? {
        if (gapCount <= 0) return null
        val avg = gapSumMs.toDouble() / gapCount
        return "${gapMinMs}/${"%.0f".format(avg)}/${gapMaxMs}ms"
    }

    private fun recordFrameGap() {
        val now = System.nanoTime()
        val prev = lastFrameGapNanos
        lastFrameGapNanos = now
        if (prev == 0L) return
        val gap = (now - prev) / 1_000_000L
        if (gap <= 0L) return
        if (gapMinMs == 0L || gap < gapMinMs) gapMinMs = gap
        if (gap > gapMaxMs) gapMaxMs = gap
        gapSumMs += gap
        gapCount++
    }

    private class ScaleScratch {
        var srcRowBuf: ByteArray = ByteArray(0)
        var dstRowBuf: ByteArray = ByteArray(0)
        var colMap: IntArray = IntArray(0)
        var colMapSrcW: Int = 0
        var colMapDstW: Int = 0
    }

    private val liveScaleScratch = ScaleScratch()
    private val incomingScaleScratch = ScaleScratch()

    // ── 状态 ────────────────────────────────────────────────────────────────

    private data class VideoSnapshotMeta(
        val width: Int,
        val height: Int,
        val codecName: String,
        val extradata: ByteArray?,
    )

    private val released = AtomicBoolean(false)
    private val stopped = AtomicBoolean(true)

    /**
     * 仅保护轻量字段读写与租约交接；绝不在持有此锁时做网络 I/O、首帧等待或 `Thread.join()`。
     */
    private val stateLock = Any()

    /**
     * 保护单容器混流音频（[audioDemuxer] == null）的解码/排空与释放互斥。
     * 绝不与 [stateLock] 嵌套获取，避免死锁。
     */
    private val muxedAudioLock = Any()

    /** 会话代际号：每次起停/切换/seek 递增，用于拒绝过期操作。 */
    private val sessionEpoch = AtomicLong(0L)

    /** 正在 `open()` 或 `seekTo()` 中的解封装器集合，供异步中止及时唤醒阻塞 I/O。 */
    private val activeOpeningDemuxers = ConcurrentHashMap.newKeySet<FfmpegDemuxer>()

    private inline fun <T> trackOpening(dm: FfmpegDemuxer, block: () -> T): T {
        activeOpeningDemuxers.add(dm)
        return try {
            block()
        } finally {
            activeOpeningDemuxers.remove(dm)
        }
    }

    /** 解码循环线程。每会话一条，串行访问 demuxer/solver。 */
    @Volatile
    private var decodeThread: Thread? = null

    /** 当前 live（或回放）视频解码线程租约。 */
    @Volatile
    private var videoLease: NativeWorkerLease? = null

    /** 当前独立音频线程租约。 */
    @Volatile
    private var audioLease: NativeWorkerLease? = null

    /** 当前回放音频线程租约。 */
    @Volatile
    private var replayAudioLease: NativeWorkerLease? = null

    /** 当前 live 流的不可变快照元数据（供渲染线程安全读取）。 */
    @Volatile
    private var videoSnapshotMeta: VideoSnapshotMeta? = null

    /**
     * 独立音频线程，仅在 [audioDemuxer] 非 null 时启动。
     *
     * 为什么必须单独一条线程：`av_read_frame` 在网络上会阻塞，若音频包也在视频
     * 线程里读，两个输入互相拖累（视频等音频的网络抖动 → 掉帧）。分开读之后
     * 音视频各自推进，只有 [FfmpegAudioOutput] 的节奏把它们对齐。
     */
    @Volatile
    private var audioThread: Thread? = null

    @Volatile
    private var demuxer: FfmpegDemuxer? = null
    @Volatile
    private var solver: AndroidMediaCodecHwSolver? = null

    /**
     * 音频独立解封装器（DASH 分离源：视频 URL 与 音频 URL 分开）。
     *
     * 非 null 时表示当前会话的音频来自另一个输入；此时 `demuxer` 只负责视频。
     * null 表示单容器，音频（如有）从主 `demuxer` 读，由 `startAudio` 负责。
     */
    @Volatile
    private var audioDemuxer: FfmpegDemuxer? = null

    /**
     * 音频解码器，仅在源里真有音频流、且本平台有 PCM 输出时才创建。
     *
     * `null` 有明确含义：「本会话不出声音」。桌面与 Android 的差别只体现在
     * [FfmpegAudioOutput.hasDevice] 上，解码循环不必知道平台。
     */
    @Volatile
    private var audioDecoder: FfmpegAudioDecoder? = null

    /** 音频输出（设备 + 节奏 + 时钟）。[FfmpegAudioOutput.hasDevice] 为 false 时永不为 active。 */
    @Volatile
    private var audioOutput: FfmpegAudioOutput? = null

    /** 音频流的包计数，仅用于诊断「音轨比视频短」这类报告。 */
    @Volatile
    private var audioPacketsRead = 0L

    /** 音频累计播放时长（纳秒），诊断用。 */
    @Volatile
    private var audioPlayedNanos = 0L

    /** 当前流集合与偏移，供 [suspend] / [resume] 重新打开。 */
    @Volatile
    private var currentStreamSet: ActiveStreams? = null
    @Volatile
    private var currentOffsetNanos: Long = 0L
    @Volatile
    private var currentQuality = 0

    /** 当前是否在播放（已起播且未被停止）。 */
    @Volatile
    private var playing = false
    override val isPlaying: Boolean get() = playing && !stopped.get()

    /**
     * 起播期间「是否已经把第一帧交出去」。
     *
     * [start] 是同步约定（调用方拿到 true 就认为有画面了），但解封装 + 首帧解码需要
     * 若干百毫秒，所以用这个闩等待，超时按失败处理。
     *
     * 必须是 `var` 而不是 `val`：`CountDownLatch` 一旦计数归零就无法复位，而同一个会话
     * 会因为 seek / 质量切换 / resume 反复 [start]。若复用同一个闩，第二次起播会立刻
     * 「等到」上一轮留下的计数，于是永远观察到首帧成功——假成功比超时更糟。
     */
    @Volatile
    private var firstFrameLatch = java.util.concurrent.CountDownLatch(1)
    @Volatile
    private var firstFrameFired = false

    /** Stream-PTS-to-clock alignment offset for live playback. */
    @Volatile
    private var ptsClockOffsetNanos: Long = 0L

    /** Stream-PTS-to-clock alignment offset for the incoming quality-switch channel. */
    @Volatile
    private var incomingPtsClockOffsetNanos: Long = 0L

    /**
     * 起播 seek 的目标时刻（微秒）。早于它的帧全部丢弃。
     *
     * `av_seek_frame` 只能定位到目标**之前**的最近关键帧，所以 seek 之后解码器会先吐出
     * 关键帧到目标之间那一小段。不丢就会看到「拖到 10:00，先闪 2 秒 9:58 的画面」。
     * [Long.MIN_VALUE] 表示没有下限（从当前位置照常播）。
     */
    @Volatile
    private var discardBeforeMicros = Long.MIN_VALUE

    // ── 停靠（park）状态 ────────────────────────────────────────────────────

    private val parked = AtomicBoolean(false)
    @Volatile
    private var parkedPosition = -1L

    // ── 卸载/重现缓存与回放→直播桥接 ─────────────────────────────────────────

    /** 最近若干秒编码包的滚动窗口，[captureVideoCacheSnapshot] 从这里取可解码尾部。 */
    private val replayRing = ReplayPacketRing(
        ReplayPacketRing.DEFAULT_WINDOW_NANOS, ReplayPacketRing.DEFAULT_MAX_BYTES,
    )

    /** 最近几秒解码 PCM 的滚动缓冲，[captureAudioPcm] 从这里取尾部。 */
    private val pcmRing = PcmRingBuffer(2_000_000_000L)

    /** 正在回放缓存画面（尚未接上直播）。 */
    @Volatile
    private var replaying = false

    /** 回放→直播桥接的目标位置；[Long.MAX_VALUE] 表示没有桥接在飞。 */
    @Volatile
    private var bridgeEdgeNanos: Long = Long.MAX_VALUE

    // ── 帧 sinks ────────────────────────────────────────────────────────────

    override var popoutFrameSink: ((ByteBuffer, Int, Int, FramePixelFormat) -> Unit)? = null
    override var previewFrameSink: ((ByteBuffer, Int, Int, FramePixelFormat) -> Unit)? = null
    override var ambientLightSink: ((ByteBuffer, Int, Int, FramePixelFormat) -> Unit)? = null

    // ── 渲染线程半边 ────────────────────────────────────────────────────────

    init {
        // 与 libvlc 会话同样的显示时刻选择：每个待显示帧带内容 PTS，渲染线程取「当前播放
        // 位置应显示的那一帧」，而不是「最后到达的那一帧」。40ms 容差对应 25fps。
        surface.enableDisplaySync({ currentPacingNanos() }, DISPLAY_SYNC_FRAME_NS)
        // 预热通道与 live 同一条时间轴（同一 offset 起点），用同一个时钟。
        incomingSurface.enableDisplaySync({ currentPacingNanos() }, DISPLAY_SYNC_FRAME_NS)
    }

    override fun textureFilled(): Boolean = surface.textureFilled()

    override fun updateFrame(texture: GpuTextureRef, actualW: Int, actualH: Int): Boolean {
        if (actualW != expectedW || actualH != expectedH) {
            // 渲染线程给的尺寸是权威尺寸：采纳它，并丢掉按旧尺寸排队的帧，
            // 下一帧发布时会按新尺寸缩放，此后的上传就能对上。
            if (actualW > 0 && actualH > 0) {
                expectedW = actualW
                expectedH = actualH
            }
            surface.clear()
            return false
        }
        return surface.updateFrame(texture, actualW, actualH, expectedW, expectedH)
    }

    override fun updateFramePlanar(
        y: GpuTextureRef, u: GpuTextureRef, v: GpuTextureRef, actualW: Int, actualH: Int,
    ): Boolean = false // 本会话只产出打包 BGRA，平面通道无意义

    override fun clearFrame() = surface.clear()

    override fun hasIncoming(): Boolean = incomingActive && incomingSolver != null && !incomingAborted.get()

    override fun updateIncomingFrame(texture: GpuTextureRef, actualW: Int, actualH: Int): Boolean {
        if (actualW != incomingExpectedW || actualH != incomingExpectedH) {
            // 渲染线程给的 pending 纹理尺寸是权威尺寸：采纳它并丢掉按旧尺寸排队的帧，
            // 下一帧会按新尺寸缩放（与 live 的 updateFrame 同一套约定）。
            if (actualW > 0 && actualH > 0) {
                incomingExpectedW = actualW
                incomingExpectedH = actualH
            }
            incomingSurface.clear()
            return false
        }
        return incomingSurface.updateFrame(
            texture, actualW, actualH, incomingExpectedW, incomingExpectedH,
        )
    }

    override fun updateIncomingFramePlanar(
        y: GpuTextureRef, u: GpuTextureRef, v: GpuTextureRef, actualW: Int, actualH: Int,
    ): Boolean = false // 本会话只产出打包 BGRA，平面通道无意义

    /**
     * 把预热好的质量通道提升为 live。
     *
     * 顺序：先停掉旧 live 的视频解码线程（它攥着旧 solver，不先停就会在释放后继续解码），
     * 再把预热通道的 solver \/ demuxer \/ surface \/ 尺寸 \/ 流集合 \/ 质量档整体接管到
     * live 字段上，然后用这对预热好的 solver \/ demuxer 起一条**正式的 live 解码循环**
     * （[startDecodeLoop] → [decodeLoop] → [deliverFrame]，带 replayRing \/ fps 全套记账）。
     * 预热线程本身属于「预热模式」只进 [incomingSurface]，在提升时被中止；它不能直接
     * 转正，否则 live 的记账会缺一段。
     *
     * 返回 false 表示预热已经被取消（[incomingAborted]），调用方应丢弃 staged 纹理。
     */
    override fun promoteIncoming(): Boolean {
        val warmLease: NativeWorkerLease
        val warmDemuxer: FfmpegDemuxer
        val warmSolver: AndroidMediaCodecHwSolver
        val warmStreamSet: ActiveStreams?
        val warmQuality: Int
        val warmExpectedW: Int
        val warmExpectedH: Int
        val warmDiscardFloor: Long
        val warmPtsOffset: Long
        val warmMeta: VideoSnapshotMeta?
        val epoch: Long

        synchronized(stateLock) {
            if (released.get() || stopped.get() || incomingAborted.get() || !incomingActive) return false
            val l = incomingLease ?: return false
            val s = incomingSolver ?: return false
            val d = incomingDemuxer ?: return false
            warmLease = l
            warmDemuxer = d
            warmSolver = s
            warmStreamSet = incomingStreamSet
            warmQuality = incomingQuality
            warmExpectedW = incomingExpectedW
            warmExpectedH = incomingExpectedH
            warmDiscardFloor = incomingDiscardBeforeMicros
            warmPtsOffset = incomingPtsClockOffsetNanos
            warmMeta = incomingSnapshotMeta
            epoch = sessionEpoch.get()

            incomingAborted.set(true)
            incomingActive = false
            incomingHasFrame = false
            incomingLease = null
            incomingThread = null
            incomingSolver = null
            incomingDemuxer = null
            incomingStreamSet = null
            incomingQuality = 0
            incomingExpectedW = 0
            incomingExpectedH = 0
            incomingDiscardBeforeMicros = Long.MIN_VALUE
            incomingPtsClockOffsetNanos = 0L
            incomingSnapshotMeta = null
        }

        // 1) 在锁外等待预热线程退出并转移原生资源所有权（不触发 onAbort，保持新 demuxer 打开）。
        //    若超时未退出，lease 会自动中止并把关闭延后到线程退出时执行；live 视频不受影响。
        if (!warmLease.tryTransferOwnership(PROMOTE_JOIN_TIMEOUT_MS)) {
            logger.warn("{} promoteIncoming: warm thread did not exit in time; keeping live", debugLabel)
            return false
        }

        val prevVideoLease: NativeWorkerLease?
        val newW: Int
        val newH: Int
        val newQuality: Int
        val liveLease: NativeWorkerLease
        val liveThread: Thread
        synchronized(stateLock) {
            if (released.get() || stopped.get() || sessionEpoch.get() != epoch) {
                runCatching { warmSolver.close() }
                runCatching { warmDemuxer.close() }
                return false
            }

            // 2) 摘下旧 live 视频租约（稍后在锁外非阻塞中止，绝不阻塞渲染线程）。
            prevVideoLease = videoLease
            videoLease = null
            decodeThread = null

            // 3) 交换 surface 与接管状态。
            val oldSurface = surface
            surface = incomingSurface
            incomingSurface = oldSurface

            expectedW = warmExpectedW
            expectedH = warmExpectedH
            newW = expectedW
            newH = expectedH
            discardBeforeMicros = warmDiscardFloor
            ptsClockOffsetNanos = warmPtsOffset

            solver = warmSolver
            demuxer = warmDemuxer
            videoSnapshotMeta = warmMeta
            currentStreamSet = warmStreamSet ?: currentStreamSet
            currentQuality = warmQuality
            newQuality = currentQuality
            stopped.set(false)

            val built = buildLiveDecodeLoop(warmDemuxer, warmSolver, epoch)
            liveLease = built.first
            liveThread = built.second
            videoLease = liveLease
            decodeThread = liveThread
            playing = true
        }

        liveThread.start()

        // 4) 在锁外非阻塞地通知旧 live 视频线程退出并在其退出后自释放旧 solver/demuxer。
        prevVideoLease?.stopAndClose(waitForThread = false, joinTimeoutMs = 0L)

        logger.info(
            "{} promoted incoming quality {} ({}x{})",
            debugLabel, newQuality, newW, newH,
        )
        return true
    }

    // ── 起播 / 停止 ─────────────────────────────────────────────────────────

    /**
     * 起播 [streamSet]。
     *
     * 打开解封装器 → 由策略选定解码后端 → 打开解码器 → 起解码线程 → **等首帧**。
     * 返回 true 意味着第一个帧已经交给 [FrameSurface]，调用方可以认为有画面了。
     *
     * 硬解打不开时会问 [FfmpegCodecScheduler.reportFailure] 要下一档并重试，
     * 一直到链尾；链尾仍失败才返回 false（上层据此报错）。
     */
    override fun start(streamSet: ActiveStreams, offsetNanos: Long, lastQuality: Int): Boolean {
        if (released.get()) return false
        // 起播前的清理顺序很重要：先让解码线程退出，否则它会继续用即将被释放的
        // native 上下文，属于「关掉时偶发 SIGSEGV」的典型成因。
        // 设备里可能还有上一轮的音频，必须一起丢掉，否则起播会先播一段旧声音。
        runCatching { audioOutput?.flush() }
        stopIncoming()
        stopPipeline(waitForThread = true)

        val startEpoch: Long
        synchronized(stateLock) {
            if (released.get()) return false
            startEpoch = sessionEpoch.incrementAndGet()
            currentStreamSet = streamSet
            currentOffsetNanos = offsetNanos
            currentQuality = lastQuality
            stopped.set(false)
            parked.set(false)
            parkedPosition = -1L
            replaying = false
            bridgeEdgeNanos = Long.MAX_VALUE
            replayRing.clear()
            pcmRing.clear()
            ptsClockOffsetNanos = 0L
            firstFrameFired = false
            resetFirstFrameLatch()
            clock.reset(offsetNanos)
        }

        val dm = openDemuxerWithBackups(
            stream = streamSet.currentVideo,
            audioOnly = false,
            isAborted = { stopped.get() || released.get() || sessionEpoch.get() != startEpoch },
            label = "video demuxer",
        ) ?: run {
            if (sessionEpoch.get() == startEpoch) stopped.set(true)
            return false
        }

        val codec = FfmpegCodec.fromName(FfmpegDemuxer.codecName(dm.videoCodecId))
        var selection = FfmpegCodecScheduler.selectBackend(
            codec,
            useHwAccel,
            noHardwareAccel = MediaDiagnostics.noHardwareAccel,
        )
        if (selection == null) {
            logger.warn("{} no FFmpeg backend for {} — giving up", debugLabel, codec)
            dm.close()
            stopped.set(true)
            return false
        }
        val sv = openSolverWithFallback(dm, codec, selection) ?: run {
            logger.warn("{} all FFmpeg backends failed for {}", debugLabel, codec)
            dm.close()
            stopped.set(true)
            return false
        }
        if (stopped.get() || released.get() || sessionEpoch.get() != startEpoch) {
            sv.close()
            dm.close()
            return false
        }

        val snapshotMeta = VideoSnapshotMeta(
            width = dm.videoWidth,
            height = dm.videoHeight,
            codecName = FfmpegDemuxer.codecName(dm.videoCodecId),
            extradata = dm.videoExtradata(),
        )

        // 起播偏移必须在这里落实：`av_seek_frame` 只能定位到目标之前的关键帧，
        // 所以还要记住目标时刻，让 [deliverFrame] 把关键帧到目标之间那段丢掉，
        // 否则 seek 到 10 分钟会先播从 9:58 关键帧开始的画面。
        // 偏移为 0 时不必 seek（open 之后本来就在开头）。
        if (offsetNanos > 0L) {
            val targetMicros = offsetNanos / 1_000L
            if (trackOpening(dm) { dm.seekTo(targetMicros) }) {
                sv.flush()
                discardBeforeMicros = targetMicros
            } else {
                // seek 失败不致命：从开头播总比不给画面好，但要说清楚发生了什么。
                logger.warn(
                    "{} seek to {}ns failed ({}); playing from start",
                    debugLabel, offsetNanos, dm.lastError,
                )
            }
        } else {
            discardBeforeMicros = Long.MIN_VALUE
        }
        if (stopped.get() || released.get() || sessionEpoch.get() != startEpoch) {
            sv.close()
            dm.close()
            return false
        }

        val (audioDm, isSeparateAudio) = resolveAudioSource(streamSet, dm, offsetNanos, startEpoch)
        val installed = synchronized(stateLock) {
            if (stopped.get() || released.get() || sessionEpoch.get() != startEpoch) {
                false
            } else {
                demuxer = dm
                solver = sv
                videoSnapshotMeta = snapshotMeta
                true
            }
        }
        if (!installed) {
            if (isSeparateAudio) runCatching { audioDm.close() }
            sv.close()
            dm.close()
            return false
        }

        selection = FfmpegCodecScheduler.activeSelection ?: selection
        com.dreamdisplaysx.media.player.MediaPlayer.currentDecoder.set(selection.decoderName)
        logger.info(
            "{} started: codec={} backend={} (chain {})",
            debugLabel, codec, selection.decoderName,
            FfmpegHwBackendPolicy.describe(selection.chain),
        )

        // 音频：源里有音频流、且本平台有 PCM 设备时才起。失败一律不致命——
        // 画面已经能出，把整条播放拖垮只为了声音是错误的取舍。
        startAudio(audioDm, isSeparateAudio, offsetNanos, startEpoch)

        if (!startDecodeLoop(dm, sv, startEpoch)) {
            stopPipeline(waitForThread = true)
            return false
        }
        synchronized(stateLock) {
            if (!stopped.get() && !released.get() && sessionEpoch.get() == startEpoch) {
                playing = true
            }
        }

        // 等首帧：起播是同步语义，没等到就当作失败，避免上层以为在播其实黑屏。
        val got = try {
            firstFrameLatch.await(FIRST_FRAME_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        val succeeded = got && firstFrameFired && !stopped.get() && !released.get() &&
            sessionEpoch.get() == startEpoch
        if (!succeeded) {
            if (!got) {
                logger.error("{} first frame timeout ({}ms)", debugLabel, FIRST_FRAME_TIMEOUT_MS)
            }
            stopPipeline(waitForThread = true)
            return false
        }
        return true
    }

    /**
     * 从 [selection] 开始，逐档尝试打开解码器；每一档失败就问调度器要下一档。
     *
     * @return 打开成功且已经记入调度器的解码器；全部失败返回 null
     */
    private fun openSolverWithFallback(
        dm: FfmpegDemuxer,
        codec: FfmpegCodec,
        first: FfmpegHwSelection,
    ): AndroidMediaCodecHwSolver? {
        val extradata = dm.videoExtradata()
        var sel: FfmpegHwSelection? = first
        while (sel != null) {
            val candidate = AndroidMediaCodecHwSolver(
                width = dm.videoWidth,
                height = dm.videoHeight,
                decoderName = sel.decoderName,
                kind = sel.kind,
            )
            if (candidate.open(extradata)) return candidate
            logger.warn(
                "{} backend '{}' failed to open: {}",
                debugLabel, sel.decoderName, candidate.lastError,
            )
            candidate.close()
            val failed = sel
            sel = FfmpegCodecScheduler.reportFailure(failed, candidate.lastError)
            if (sel == null) {
                logger.warn("{} chain exhausted, no further backend", debugLabel)
                return null
            }
        }
        return null
    }

    /**
     * Tries [stream]'s primary URL followed by its distinct [MediaStream.backupUrls].
     *
     * Aborted attempts return `null` silently without logging transport errors or trying backups.
     */
    private fun openDemuxerWithBackups(
        stream: MediaStream,
        audioOnly: Boolean,
        isAborted: () -> Boolean,
        label: String,
    ): FfmpegDemuxer? {
        val rawCandidates = (listOf(stream.url) + stream.backupUrls)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (rawCandidates.isEmpty()) {
            logger.warn("{} {}: blank url", debugLabel, label)
            return null
        }
        val (usable, penalized) = rawCandidates.partition { CdnSpeedProbe.isHostUsable(it) }
        val candidates = usable + penalized
        val failedUrls = ArrayList<String>()
        for ((index, rawUrl) in candidates.withIndex()) {
            if (isAborted()) return null
            val safeUrl = runCatching { MediaHostGuard.resolveSafeUrl(rawUrl) }.getOrElse { error ->
                logger.warn("{} {}: unsafe url {}: {}", debugLabel, label, rawUrl, error.message)
                continue
            }
            val dm = FfmpegDemuxer(
                safeUrl,
                referer = refererFor(safeUrl),
                userAgent = USER_AGENT,
                audioOnly = audioOnly,
            )
            val opened = trackOpening(dm) { dm.open() }
            if (!opened) {
                val err = dm.lastError
                val wasAborted = dm.isAborted || isAborted()
                dm.close()
                if (wasAborted) return null
                failedUrls += rawUrl
                logger.warn(
                    "{} {} open failed ({}/{}): {}",
                    debugLabel, label, index + 1, candidates.size, err,
                )
                continue
            }
            if (isAborted()) {
                dm.close()
                return null
            }
            if (audioOnly && dm.audioStreamIndex < 0) {
                failedUrls += rawUrl
                logger.warn("{} {} candidate {}/{} has no audio stream", debugLabel, label, index + 1, candidates.size)
                dm.close()
                continue
            }
            if (failedUrls.isNotEmpty()) {
                val winnerHost = MediaHosts.hostOf(rawUrl)
                for (failed in failedUrls) {
                    if (MediaHosts.hostOf(failed) != winnerHost) {
                        CdnSpeedProbe.penalizeHost(failed)
                    }
                }
            }
            if (index > 0) {
                logger.info("{} {} opened backup candidate {}/{}", debugLabel, label, index + 1, candidates.size)
            }
            return dm
        }
        return null
    }

    /**
     * Hands the master clock smoothly from a finished/failed [FfmpegAudioOutput] back to
     * [PlaybackClock] so video pacing never stalls on a frozen `playedBytes` counter.
     */
    private fun handOffAudioClock(out: FfmpegAudioOutput) {
        val pos = out.positionNanos()
        clock.rebaseTo(pos)
        out.abort()
    }

    /**
     * 选出本次起播的音频输入。
     *
     * 三种情况，按顺序判断：
     * 1. 主 demuxer 自己就有音频流（单容器 / muxed）→ 直接用它，不必开第二个输入；
     * 2. 主 demuxer 没有音频，但 [ActiveStreams.currentAudio] 指向另一个 URL
     *    （Bilibili DASH 把音频拆成独立一路）→ 为它开一个纯音频 [FfmpegDemuxer]，
     *    并记到 [audioDemuxer]；
     * 3. 都没有 → 返回主 demuxer（它的 `audioStreamIndex < 0`，[startAudio] 会安静跳过）。
     *
     * 失败一律回落到主 demuxer：宁可无声，也不能因为音频把画面拖垮。
     */
    private fun resolveAudioSource(
        streamSet: ActiveStreams,
        videoDemuxer: FfmpegDemuxer,
        offsetNanos: Long,
        expectedEpoch: Long,
    ): Pair<FfmpegDemuxer, Boolean> {
        if (!FfmpegAudioSourcePolicy.needsSeparateInput(
                streamSet.currentVideo.url, streamSet.currentAudio.url,
                videoDemuxer.audioStreamIndex >= 0,
            )) return videoDemuxer to false

        val adm = openDemuxerWithBackups(
            stream = streamSet.currentAudio,
            audioOnly = true,
            isAborted = { stopped.get() || released.get() || sessionEpoch.get() != expectedEpoch },
            label = "audio demuxer",
        ) ?: return videoDemuxer to false
        // 音频独立输入必须自己定位到播放位置，否则换轨后声音从 0 秒开始而画面在中段。
        if (offsetNanos > 0L) {
            val targetMicros = offsetNanos / 1_000L
            if (!trackOpening(adm) { adm.seekTo(targetMicros) }) {
                if (!adm.isAborted && !stopped.get() && !released.get() && sessionEpoch.get() == expectedEpoch) {
                    logger.warn(
                        "{} audio seek to {}ns failed ({}); audio will start from the top",
                        debugLabel, offsetNanos, adm.lastError,
                    )
                }
            }
        }
        if (stopped.get() || released.get() || sessionEpoch.get() != expectedEpoch) {
            adm.close()
            return videoDemuxer to false
        }
        logger.info(
            "{} audio uses a separate input ({} track(s), {}ns offset)",
            debugLabel, adm.audioTrackCount(), offsetNanos,
        )
        return adm to true
    }

    /**
     * 起音频通路：定位到的音频流 → [FfmpegAudioDecoder] → [FfmpegAudioOutput]。
     *
     * 四种「不出声音」的情况都在这里安静地结束，且**都不影响视频**：
     *  - 源里没有音频流（静音视频、部分直播分片）；
     *  - 本平台没有 PCM 设备；
     *  - 解码器打不开（不认识的编码、缺解码器）；
     *  - 设备打不开（无声卡、被独占）。
     *
     * 之所以把四条全部按「静音」处理而不是按失败处理：画面已经能出了，为了
     * 声音把整条播放判定为失败，用户看到的是黑屏而不是无声，那是更糟的结果。
     */
    private fun startAudio(
        dm: FfmpegDemuxer,
        isSeparateInput: Boolean,
        offsetNanos: Long,
        expectedEpoch: Long,
    ) {
        stopAudio()
        audioPacketsRead = 0L
        audioPlayedNanos = 0L

        if (stopped.get() || released.get() || sessionEpoch.get() != expectedEpoch) {
            if (isSeparateInput) runCatching { dm.close() }
            return
        }
        if (dm.audioStreamIndex < 0) {
            logger.debug("{} source has no audio stream", debugLabel)
            if (isSeparateInput) runCatching { dm.close() }
            return
        }
        val par = dm.audioCodecParameters
        if (par == null) {
            logger.warn("{} audio stream present but codecpar is null", debugLabel)
            if (isSeparateInput) runCatching { dm.close() }
            return
        }

        val out = FfmpegAudioOutput(debugLabel, dspStage)
        if (!out.hasDevice) {
            // 选中的是「没有设备」而不是「设备坏了」：这属于平台能力，不用 warn。
            logger.info(
                "{} no PCM output on this platform; audio stays on the other backend",
                debugLabel,
            )
            out.close()
            if (isSeparateInput) runCatching { dm.close() }
            return
        }

        val decoder = FfmpegAudioDecoder(par, debugLabel)
        if (!decoder.open()) {
            logger.warn("{} audio decoder failed to open: {}", debugLabel, decoder.lastError)
            decoder.close()
            out.close()
            if (isSeparateInput) runCatching { dm.close() }
            return
        }

        if (!out.open(offsetNanos)) {
            logger.warn("{} audio device failed to open; playing silently", debugLabel)
            decoder.close()
            out.close()
            if (isSeparateInput) runCatching { dm.close() }
            return
        }

        if (!isSeparateInput) {
            var stale = false
            synchronized(muxedAudioLock) {
                if (stopped.get() || released.get() || sessionEpoch.get() != expectedEpoch) {
                    stale = true
                } else {
                    audioDecoder = decoder
                    audioOutput = out
                    if (stopped.get() || released.get() || sessionEpoch.get() != expectedEpoch) {
                        audioDecoder = null
                        audioOutput = null
                        stale = true
                    }
                }
            }
            if (stale) {
                runCatching { decoder.close() }
                runCatching { out.close() }
                return
            }
            logger.info(
                "{} audio started: {} {}Hz/{}ch -> {}Hz stereo, at {}ns",
                debugLabel, decoder.sourceCodec, decoder.sourceSampleRate, decoder.sourceChannels,
                FfmpegAudioDecoder.TARGET_RATE, offsetNanos,
            )
            return
        }

        // DASH 分离源：音频来自独立输入，必须开一条线程专门读它，并受 NativeWorkerLease 托管。
        val lease = NativeWorkerLease(
            name = "audio-$debugLabel",
            onAbort = {
                dm.requestAbort()
                out.abort()
            },
            closeResources = {
                runCatching { decoder.close() }
                runCatching { out.close() }
                runCatching { dm.close() }
            },
        )
        val thread = Thread({
            try {
                audioDecodeLoop(lease, dm, decoder, out)
            } catch (t: Throwable) {
                logger.error("{} audio thread threw {}: {}", debugLabel, t::class.simpleName, t.message)
                if (!lease.isStopRequested && !stopped.get() && !released.get()) {
                    handOffAudioClock(out)
                }
            } finally {
                lease.onWorkerExit()
            }
        }, "MediaPlayer-ffmpeg-audio-$debugLabel")
        thread.isDaemon = true
        lease.attachThread(thread)

        val installed = synchronized(stateLock) {
            if (stopped.get() || released.get() || sessionEpoch.get() != expectedEpoch) {
                false
            } else {
                audioDemuxer = dm
                audioDecoder = decoder
                audioOutput = out
                audioLease = lease
                audioThread = thread
                true
            }
        }
        if (!installed) {
            runCatching { decoder.close() }
            runCatching { out.close() }
            runCatching { dm.close() }
            return
        }
        thread.start()
        logger.info(
            "{} audio started: {} {}Hz/{}ch -> {}Hz stereo, at {}ns",
            debugLabel, decoder.sourceCodec, decoder.sourceSampleRate, decoder.sourceChannels,
            FfmpegAudioDecoder.TARGET_RATE, offsetNanos,
        )
    }

    /**
     * 独立音频读取循环。纯音频输入里每个包都是音频包，所以只处理
     * [FfmpegDemuxer.Result.AUDIO_PACKET_READY]；EOF 正常结束，ERROR 上报后静默退出。
     */
    private fun audioDecodeLoop(
        lease: NativeWorkerLease,
        dm: FfmpegDemuxer,
        decoder: FfmpegAudioDecoder,
        out: FfmpegAudioOutput,
    ) {
        while (!lease.isStopRequested && !stopped.get() && !released.get()) {
            when (val r = dm.readPacket()) {
                FfmpegDemuxer.Result.AUDIO_PACKET_READY -> {
                    if (lease.isStopRequested || stopped.get() || released.get()) return
                    handleAudioPacketWith(dm, decoder, out)
                }
                FfmpegDemuxer.Result.EOF -> {
                    if (!lease.isStopRequested && !stopped.get() && !released.get()) {
                        drainAudioWith(decoder, out)
                        handOffAudioClock(out)
                    }
                    return
                }
                FfmpegDemuxer.Result.ERROR -> {
                    if (!lease.isStopRequested && !stopped.get() && !released.get()) {
                        logger.warn("{} audio demux error: {}", debugLabel, dm.lastError)
                        handOffAudioClock(out)
                    }
                    return
                }
                FfmpegDemuxer.Result.NOT_OPEN -> {
                    if (!lease.isStopRequested && !stopped.get() && !released.get()) {
                        handOffAudioClock(out)
                    }
                    return
                }
                else -> continue // PACKET_READY/SKIP 不会出现在纯音频输入里
            }
        }
    }

    /**
     * 把一个音频包送进解码器，并把出来的 PCM 交给设备。
     *
     * 解码器可能吞下若干包才吐一帧（AAC 的帧长与包长不严格对应），所以没有输出
     * 是常态而不是异常，这里不写日志。
     */
    private fun handleAudioPacketWith(
        dm: FfmpegDemuxer,
        decoder: FfmpegAudioDecoder,
        out: FfmpegAudioOutput,
    ) {
        val pkt = dm.rawPacket() ?: return
        val size = dm.packetSize()
        if (size <= 0) return

        audioPacketsRead++
        val decoded = decoder.decode(pkt, size) ?: return
        out.write(decoded.bytes, decoded.bytes.size)
        audioPlayedNanos += decoded.nanos()
        if (!replaying) pcmRing.append(decoded.bytes, decoded.bytes.size)
    }

    /** 单容器混流音频路径：在 [muxedAudioLock] 下串行访问 [audioDecoder]/[audioOutput]。 */
    private fun handleMuxedAudioPacket(lease: NativeWorkerLease, dm: FfmpegDemuxer) {
        synchronized(muxedAudioLock) {
            if (lease.isStopRequested || stopped.get() || released.get()) return
            val decoder = audioDecoder ?: return
            val out = audioOutput ?: return
            handleAudioPacketWith(dm, decoder, out)
        }
    }

    /**
     * 流结束时排空音频解码器。
     */
    private fun drainAudioWith(decoder: FfmpegAudioDecoder, out: FfmpegAudioOutput) {
        runCatching {
            val tail = decoder.flush()
            if (tail != null) {
                out.write(tail.bytes, tail.bytes.size)
                audioPlayedNanos += tail.nanos()
            }
        }.onFailure { logger.warn("{} audio drain failed: {}", debugLabel, it.message) }
        if (audioPacketsRead > 0L) {
            logger.debug(
                "{} audio drained: {} packets, {} ms fed",
                debugLabel, audioPacketsRead, audioPlayedNanos / 1_000_000L,
            )
        }
    }

    /** 单容器混流音频排空路径。 */
    private fun drainMuxedAudio(lease: NativeWorkerLease) {
        synchronized(muxedAudioLock) {
            if (lease.isStopRequested || stopped.get() || released.get()) return
            val decoder = audioDecoder ?: return
            val out = audioOutput ?: return
            drainAudioWith(decoder, out)
        }
    }

    /** 释放音频通路。可重复调用。 */
    private fun stopAudio() {
        val prevAudioLease: NativeWorkerLease?
        val prevReplayAudio: NativeWorkerLease?
        val orphanAudioDemuxer: FfmpegDemuxer?
        val muxedDec: FfmpegAudioDecoder?
        val muxedOut: FfmpegAudioOutput?

        synchronized(stateLock) {
            prevAudioLease = audioLease
            audioLease = null
            prevReplayAudio = replayAudioLease
            replayAudioLease = null
            audioThread = null
            orphanAudioDemuxer = if (prevAudioLease == null) audioDemuxer else null
            audioDemuxer = null
            muxedDec = if (prevAudioLease == null) audioDecoder else null
            muxedOut = if (prevAudioLease == null && prevReplayAudio == null) audioOutput else null
            audioDecoder = null
            audioOutput = null
        }

        prevAudioLease?.signalStop()
        prevReplayAudio?.signalStop()
        muxedOut?.abort()

        prevAudioLease?.let {
            if (!it.stopAndClose(waitForThread = true, THREAD_JOIN_TIMEOUT_MS)) {
                logger.warn("{} audio worker {} outlived join timeout; close deferred to worker exit", debugLabel, it.name)
            }
        }
        prevReplayAudio?.let {
            if (!it.stopAndClose(waitForThread = true, THREAD_JOIN_TIMEOUT_MS)) {
                logger.warn("{} replay audio worker {} outlived join timeout; close deferred to worker exit", debugLabel, it.name)
            }
        }
        if (muxedDec != null || muxedOut != null) {
            synchronized(muxedAudioLock) {
                runCatching { muxedDec?.close() }
                runCatching { muxedOut?.close() }
            }
        }
        runCatching { orphanAudioDemuxer?.close() }
    }

    /** 构建 live 解码循环及其 [NativeWorkerLease]（不启动线程，供 [startDecodeLoop] 与 [promoteIncoming] 共用）。 */
    private fun buildLiveDecodeLoop(
        dm: FfmpegDemuxer,
        initialSolver: AndroidMediaCodecHwSolver,
        expectedEpoch: Long,
    ): Pair<NativeWorkerLease, Thread> {
        val solverRef = AtomicReference<AndroidMediaCodecHwSolver?>(initialSolver)
        val lease = NativeWorkerLease(
            name = "video-$debugLabel",
            onAbort = {
                // 不在这里 abort audioOutput：质量切换 promoteIncoming 会退役旧视频线程，
                // 真正的全停（stopPipeline/pauseNow/stopNow）会显式 abort 音频输出。
                dm.requestAbort()
            },
            closeResources = {
                runCatching { solverRef.getAndSet(null)?.close() }
                runCatching { dm.close() }
            },
        )
        val thread = Thread({
            try {
                decodeLoop(lease, dm, solverRef, expectedEpoch)
            } catch (t: Throwable) {
                // 绝不让异常穿透到线程默认处理器：那会把整条播放静默掐断而没有日志。
                logger.error("{} decode loop threw {}: {}", debugLabel, t::class.simpleName, t.message)
                if (!lease.isStopRequested && !stopped.get() && !released.get() &&
                    sessionEpoch.get() == expectedEpoch
                ) {
                    onStreamEnd(t.message ?: "ffmpeg decode failed", false)
                }
            } finally {
                lease.onWorkerExit()
            }
        }, "MediaPlayer-ffmpeg-$debugLabel")
        thread.isDaemon = true
        lease.attachThread(thread)
        return lease to thread
    }

    /**
     * 起解码线程。
     *
     * 线程体是「读包 → 送解码 → 交付帧」的紧循环。三种结束方式：EOF（正常结束）、
     * 错误（上报给上层）、以及 [stopPipeline] 中止租约（静默退出）。
     */
    private fun startDecodeLoop(
        dm: FfmpegDemuxer,
        initialSolver: AndroidMediaCodecHwSolver,
        expectedEpoch: Long,
    ): Boolean {
        val (lease, thread) = buildLiveDecodeLoop(dm, initialSolver, expectedEpoch)
        val installed = synchronized(stateLock) {
            if (stopped.get() || released.get() || sessionEpoch.get() != expectedEpoch) {
                false
            } else {
                videoLease = lease
                decodeThread = thread
                true
            }
        }
        if (!installed) {
            return false
        }
        thread.start()
        return true
    }

    private fun decodeLoop(
        lease: NativeWorkerLease,
        dm: FfmpegDemuxer,
        solverRef: AtomicReference<AndroidMediaCodecHwSolver?>,
        expectedEpoch: Long,
    ) {
        var sv = solverRef.get() ?: return
        while (!lease.isStopRequested && !stopped.get() && !released.get()) {
            when (val r = dm.readPacket()) {
                FfmpegDemuxer.Result.PACKET_READY -> {
                    if (lease.isStopRequested || stopped.get() || released.get()) return
                    val view = dm.packetView() ?: continue
                    val size = dm.packetSize()
                    val pts = dm.packetPtsMicros()
                    if (!replaying) recordReplayPacket(dm, view, size, pts)
                    when (val dr = sv.decodePacket(
                        data = view,
                        size = size,
                        ptsMicros = pts,
                        targetWidth = expectedW,
                        targetHeight = expectedH,
                        isAborted = { lease.isStopRequested || stopped.get() || released.get() },
                    ) { framePts ->
                        // 用帧自己的 PTS，而不是刚送进去那个包的 PTS：B 帧重排后两者不同序，
                        // 拿输入包的时间戳会让显示时刻算错（画面抖动 / 显示同步失效）。
                        deliverFrame(lease, sv, framePts)
                    }) {
                        AndroidMediaCodecHwSolver.Result.FRAME_READY,
                        AndroidMediaCodecHwSolver.Result.NEED_MORE_INPUT -> Unit // 帧已在回调中交付
                        AndroidMediaCodecHwSolver.Result.EOF -> {
                            if (lease.isStopRequested || stopped.get() || released.get() ||
                                sessionEpoch.get() != expectedEpoch
                            ) return
                            clock.rebaseTo(currentPacingNanos())
                            finishNormally()
                            return
                        }
                        AndroidMediaCodecHwSolver.Result.ERROR -> {
                            if (lease.isStopRequested || stopped.get() || released.get() ||
                                sessionEpoch.get() != expectedEpoch
                            ) return
                            // 解码器出错先尝试降级：更新局部 sv 引用，绝不能继续用已关闭的旧实例。
                            val replacement = tryDecodeFallback(lease, dm, sv, solverRef)
                            if (replacement != null) {
                                sv = replacement
                                continue
                            }
                            if (lease.isStopRequested || stopped.get() || released.get() ||
                                sessionEpoch.get() != expectedEpoch
                            ) return
                            logger.error("{} decode error: {}", debugLabel, sv.lastError)
                            finishWithError(sv.lastError.ifBlank { "ffmpeg decode error" })
                            return
                        }
                        AndroidMediaCodecHwSolver.Result.NOT_OPEN -> {
                            if (lease.isStopRequested || stopped.get() || released.get() ||
                                sessionEpoch.get() != expectedEpoch
                            ) return
                            finishWithError("decoder closed unexpectedly")
                            return
                        }
                    }
                }
                // 音频包：交给音频解码器。
                FfmpegDemuxer.Result.AUDIO_PACKET_READY -> handleMuxedAudioPacket(lease, dm)
                FfmpegDemuxer.Result.EOF -> {
                    if (lease.isStopRequested || stopped.get() || released.get() ||
                        sessionEpoch.get() != expectedEpoch
                    ) return
                    sv.drain(
                        targetWidth = expectedW,
                        targetHeight = expectedH,
                        isAborted = { lease.isStopRequested || stopped.get() || released.get() },
                    ) { framePts ->
                        deliverFrame(lease, sv, framePts)
                    }
                    // 音频来自独立输入时，排空由音频线程自己负责。
                    if (audioDemuxer == null) drainMuxedAudio(lease)
                    if (lease.isStopRequested || stopped.get() || released.get() ||
                        sessionEpoch.get() != expectedEpoch
                    ) return
                    clock.rebaseTo(currentPacingNanos())
                    finishNormally()
                    return
                }
                FfmpegDemuxer.Result.ERROR -> {
                    if (lease.isStopRequested || stopped.get() || released.get() ||
                        sessionEpoch.get() != expectedEpoch
                    ) return
                    logger.warn("{} demux error: {}", debugLabel, dm.lastError)
                    finishWithError(dm.lastError.ifBlank { "ffmpeg demux error" })
                    return
                }
                FfmpegDemuxer.Result.NOT_OPEN -> {
                    if (lease.isStopRequested || stopped.get() || released.get() ||
                        sessionEpoch.get() != expectedEpoch
                    ) return
                    finishWithError("demuxer closed unexpectedly")
                    return
                }
            }
        }
    }

    /** 回放阶段：把快照包喂给解码器并交付帧，包耗尽后保持最后一帧等待直播接入。 */
    private fun startReplayDecodeLoop(
        sv: AndroidMediaCodecHwSolver,
        content: ReplaySnapshot.Content,
        expectedEpoch: Long,
    ): Boolean {
        val lease = NativeWorkerLease(
            name = "replay-video-$debugLabel",
            onAbort = {},
            closeResources = { runCatching { sv.close() } },
        )
        val thread = Thread({
            try {
                val packets = content.packets
                var buf: ByteBuffer? = null
                for (p in packets) {
                    if (lease.isStopRequested || stopped.get() || released.get()) return@Thread
                    val size = p.data.size
                    var b = buf
                    if (b == null || b.capacity() < size) {
                        b = ByteBuffer.allocateDirect(size)
                        buf = b
                    }
                    b.clear()
                    b.put(p.data)
                    b.flip()
                    when (sv.decodePacket(
                        data = b,
                        size = size,
                        ptsMicros = p.ptsMicros,
                        targetWidth = expectedW,
                        targetHeight = expectedH,
                        isAborted = { lease.isStopRequested || stopped.get() || released.get() },
                    ) { framePts ->
                        deliverFrame(lease, sv, framePts)
                    }) {
                        AndroidMediaCodecHwSolver.Result.ERROR -> {
                            if (!lease.isStopRequested && !stopped.get() && !released.get()) {
                                logger.warn("{} replay decode error: {}", debugLabel, sv.lastError)
                            }
                            return@Thread
                        }
                        else -> Unit
                    }
                }
                sv.drain(
                    targetWidth = expectedW,
                    targetHeight = expectedH,
                    isAborted = { lease.isStopRequested || stopped.get() || released.get() },
                ) { framePts ->
                    deliverFrame(lease, sv, framePts)
                }
                // 快照播完：保持画面，不做 EOS 上报——直播接入由 attachLiveAfterReplay 负责。
                while (!lease.isStopRequested && !stopped.get() && !released.get()) {
                    try {
                        Thread.sleep(50L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@Thread
                    }
                }
            } catch (t: Throwable) {
                logger.warn("{} replay loop threw {}: {}", debugLabel, t::class.simpleName, t.message)
            } finally {
                lease.onWorkerExit()
            }
        }, "MediaPlayer-ffmpeg-replay-$debugLabel")
        thread.isDaemon = true
        lease.attachThread(thread)

        val installed = synchronized(stateLock) {
            if (stopped.get() || released.get() || sessionEpoch.get() != expectedEpoch) {
                false
            } else {
                videoLease = lease
                decodeThread = thread
                true
            }
        }
        if (!installed) {
            runCatching { sv.close() }
            return false
        }
        thread.start()
        return true
    }

    /** 回放阶段的声音：把卸载时抓到的解码 PCM 直接写进输出设备。 */
    private fun startReplayAudio(audioPcm: ByteArray?, startNanos: Long, expectedEpoch: Long) {
        stopAudio()
        if (audioPcm == null || audioPcm.isEmpty()) return
        if (stopped.get() || released.get() || sessionEpoch.get() != expectedEpoch) return
        val out = FfmpegAudioOutput(debugLabel, dspStage)
        if (!out.hasDevice) {
            out.close()
            return
        }
        if (!out.open(startNanos)) {
            out.close()
            return
        }
        val lease = NativeWorkerLease(
            name = "replay-audio-$debugLabel",
            onAbort = { out.abort() },
            closeResources = { runCatching { out.close() } },
        )
        val thread = Thread({
            try {
                // write() 内部已按设备节奏分块并阻塞到写完，整块交给它即可。
                out.write(audioPcm, audioPcm.size)
            } catch (t: Throwable) {
                logger.debug("{} replay audio ended: {}", debugLabel, t.message)
            } finally {
                lease.onWorkerExit()
            }
        }, "MediaPlayer-ffmpeg-replay-audio-$debugLabel")
        thread.isDaemon = true
        lease.attachThread(thread)

        val installed = synchronized(stateLock) {
            if (stopped.get() || released.get() || sessionEpoch.get() != expectedEpoch) {
                false
            } else {
                audioOutput = out
                replayAudioLease = lease
                audioThread = thread
                true
            }
        }
        if (!installed) {
            runCatching { out.close() }
            return
        }
        thread.start()
    }

    /** 把一个视频包记入回放环（只保留可解码的尾部：快照从关键帧开始）。 */
    private fun recordReplayPacket(dm: FfmpegDemuxer, view: ByteBuffer, size: Int, ptsMicros: Long) {
        if (size <= 0) return
        val pkt = dm.rawPacket() ?: return
        val key = (pkt.flags() and avcodec.AV_PKT_FLAG_KEY) != 0
        val copy = ByteArray(size)
        val dup = view.duplicate()
        dup.position(0)
        dup.limit(size)
        dup.get(copy, 0, size)
        replayRing.add(copy, ptsMicros, key)
    }

    /**
     * 解码阶段失败后尝试换一个后端。
     *
     * 与打开阶段的降级不同：此时解码器已经跑过，必须先彻底关掉再换。
     * 强制指定（`step == -1`）时如实拒绝，不去猜用户没要求的后端。
     *
     * @return true 表示已经换到新后端并可以继续循环；false 表示无可降级
     */
    private fun tryDecodeFallback(
        lease: NativeWorkerLease,
        dm: FfmpegDemuxer,
        sv: AndroidMediaCodecHwSolver,
        solverRef: AtomicReference<AndroidMediaCodecHwSolver?>,
    ): AndroidMediaCodecHwSolver? {
        if (lease.isStopRequested || stopped.get() || released.get()) return null
        val codec = FfmpegCodec.fromName(FfmpegDemuxer.codecName(dm.videoCodecId))
        val current = FfmpegCodecScheduler.activeSelection ?: return null
        val next = FfmpegCodecScheduler.reportFailure(current, sv.lastError) ?: return null
        logger.warn(
            "{} switching decoder backend to '{}' after failure",
            debugLabel, next.decoderName,
        )
        solverRef.set(null)
        sv.close()
        if (lease.isStopRequested || stopped.get() || released.get()) return null
        val replacement = AndroidMediaCodecHwSolver(
            width = dm.videoWidth,
            height = dm.videoHeight,
            decoderName = next.decoderName,
            kind = next.kind,
        )
        if (!replacement.open(dm.videoExtradata())) {
            logger.warn("{} replacement backend '{}' failed: {}", debugLabel, next.decoderName, replacement.lastError)
            replacement.close()
            return null
        }
        if (lease.isStopRequested || stopped.get() || released.get()) {
            replacement.close()
            return null
        }
        // 新解码器必须从关键帧起步：此刻 demuxer 停在中间，直接喂包会一直解不出帧
        // （非关键帧缺少参考帧）。回到当前播放位置之前的关键帧重新解。
        val resumeAtMicros = currentPacingNanos() / 1_000L
        if (resumeAtMicros > 0L && trackOpening(dm) { dm.seekTo(resumeAtMicros) }) {
            replacement.flush()
            discardBeforeMicros = resumeAtMicros
        } else if (resumeAtMicros > 0L) {
            logger.warn(
                "{} could not re-seek to {}us after backend switch ({}); output may stall",
                debugLabel, resumeAtMicros, dm.lastError,
            )
        }
        if (lease.isStopRequested || stopped.get() || released.get()) {
            replacement.close()
            return null
        }
        solverRef.set(replacement)
        synchronized(stateLock) {
            if (videoLease === lease) solver = replacement
        }
        com.dreamdisplaysx.media.player.MediaPlayer.currentDecoder.set(next.decoderName)
        logger.info("{} decoder backend now '{}' (codec {})", debugLabel, next.decoderName, codec)
        return replacement
    }

    /**
     * 把解码器当前的 BGRA 缓冲交给渲染侧，并喂给三个可选的原始帧 sink。
     *
     * 与 libvlc 会话一样：sink 拿到的是「可见行紧密排列」的帧，尺寸按
     * [expectedW]/[expectedH]（渲染线程的纹理尺寸）缩放，而不是解码尺寸——
     * 否则 4K 源在 1080p 纹理上会直接越界。
     */
    private fun deliverFrame(lease: NativeWorkerLease, sv: AndroidMediaCodecHwSolver, ptsMicros: Long) {
        if (lease.isStopRequested || stopped.get() || released.get()) return
        // seek 之后、真正到达目标时刻之前的帧要丢掉：关键帧定位让解码起点早于目标。
        val floor = discardBeforeMicros
        if (floor != Long.MIN_VALUE && ptsMicros != AndroidMediaCodecHwSolver.AV_NOPTS_VALUE &&
            ptsMicros < floor
        ) {
            return
        }
        // 一旦越过目标，就把下限撤掉，后续帧正常交付（否则回转/时间戳跳变会永久黑屏）。
        if (floor != Long.MIN_VALUE && ptsMicros != AndroidMediaCodecHwSolver.AV_NOPTS_VALUE) {
            discardBeforeMicros = Long.MIN_VALUE
        }

        val rawPtsNanos = if (ptsMicros == AndroidMediaCodecHwSolver.AV_NOPTS_VALUE) {
            FrameSurface.SHOW_NOW
        } else {
            ptsMicros * 1_000L
        }
        if (!firstFrameFired && rawPtsNanos != FrameSurface.SHOW_NOW) {
            ptsClockOffsetNanos = FfmpegVideoPacer.initialPtsOffset(rawPtsNanos, currentPacingNanos())
        }
        val ptsNanos = if (rawPtsNanos == FrameSurface.SHOW_NOW) {
            FrameSurface.SHOW_NOW
        } else {
            rawPtsNanos - ptsClockOffsetNanos
        }
        if (firstFrameFired && ptsNanos != FrameSurface.SHOW_NOW) {
            val present = FfmpegVideoPacer.awaitFrameSlot(
                alignedPtsNanos = ptsNanos,
                clockNanos = ::currentPacingNanos,
                isAborted = { lease.isStopRequested || stopped.get() || released.get() },
                shouldYieldForAudio = {
                    audioDemuxer == null &&
                        audioOutput?.let { it.isActive && it.bufferedNanos() < FfmpegVideoPacer.MUXED_AUDIO_FLOOR_NS } == true
                },
            )
            if (!present) return
        }

        val src = sv.outputBgra() ?: return
        val srcW = sv.frameWidth
        val srcH = sv.frameHeight
        if (srcW <= 0 || srcH <= 0) return

        val ew = if (expectedW > 0) expectedW else srcW
        val eh = if (expectedH > 0) expectedH else srcH
        val frameSize = ew * eh * 4

        val spare = surface.takeOrAllocate(frameSize)
        spare.clear()
        try {
            if (srcW == ew && srcH == eh) {
                spare.put(src)
            } else {
                if (!scaleInto(src, srcW, srcH, spare, ew, eh, liveScaleScratch)) return
            }
            spare.flip()
        } catch (t: Throwable) {
            // 缓冲容量不足等：这一帧丢掉，但不要杀死整条管线。
            logger.warn("{} frame copy failed: {}", debugLabel, t.message)
            return
        }

        if (lease.isStopRequested || stopped.get() || released.get()) return

        // 原始帧 sink（弹出窗口 / 预览 / 氛围灯）。诊断可开关，和 libvlc 侧一致。
        popoutFrameSink?.let { runCatching { it(spare, ew, eh, FramePixelFormat.BGRA32) } }
        previewFrameSink?.let { runCatching { it(spare, ew, eh, FramePixelFormat.BGRA32) } }
        ambientLightSink?.let { runCatching { it(spare, ew, eh, FramePixelFormat.BGRA32) } }

        surface.present(spare, ptsNanos)
        lastFrame.set(System.nanoTime())

        // FPS 与帧间隔统计
        val now = System.nanoTime()
        if (fpsWindowStartNanos == 0L) fpsWindowStartNanos = now
        fpsFrames++
        recordFrameGap()
        val elapsed = now - fpsWindowStartNanos
        if (elapsed >= 1_000_000_000L) {
            val fps = fpsFrames.toDouble() * 1_000_000_000.0 / elapsed
            fpsValue = if (fpsValue <= 0.0) fps else fpsValue * 0.5 + fps * 0.5
            fpsFrames = 0L
            fpsWindowStartNanos = now
        }

        if (!firstFrameFired) {
            firstFrameFired = true
            clock.markFirstFrame()
            firstFrameLatch.countDown()
            logger.info("{} first frame delivered {}x{} (ffmpeg)", debugLabel, ew, eh)
        }
    }

    /**
     * 把 [src] 里的 [srcW]×[srcH] BGRA 缩放/裁剪到 [dst] 的 [dstW]×[dstH]。
     *
     * 只在「解码尺寸 ≠ 纹理尺寸」时走（质量切换的过渡帧、纹理尺寸刚被渲染线程改动），
     * 所以正确性优先于画质：按源行整行拷进 [ByteArray] 一次，再按目标列挑像素。
     *
     * 为什么不像朴素写法那样逐字节 `get`/`put`：1080p 一帧是 8.3MB、两百多万次跨界
     * JNI 调用，一帧就能吃掉几十毫秒，直接把解码线程拖成幻灯片。这里每个源行只做
     * 一次批量 `get`，每目标行只做一次批量 `put`，跨界次数与行数同阶。
     */
    private fun scaleInto(
        src: ByteBuffer, srcW: Int, srcH: Int,
        dst: ByteBuffer, dstW: Int, dstH: Int,
        scratch: ScaleScratch,
    ): Boolean {
        if (dstW <= 0 || dstH <= 0 || srcW <= 0 || srcH <= 0) return false
        val srcRow = srcW * 4
        val dstRow = dstW * 4
        if (dst.capacity() < dstRow * dstH) return false
        if (src.capacity() < srcRow * srcH) return false

        val srcView = src.duplicate().also { it.position(0).limit(srcRow * srcH) }
        if (scratch.srcRowBuf.size < srcRow) scratch.srcRowBuf = ByteArray(srcRow)
        if (scratch.dstRowBuf.size < dstRow) scratch.dstRowBuf = ByteArray(dstRow)
        val srcRowBuf = scratch.srcRowBuf
        val dstRowBuf = scratch.dstRowBuf

        // 预先算好每个目标列对应的源列，避免在内层循环里做除法，并在尺寸未变时复用。
        if (scratch.colMapSrcW != srcW || scratch.colMapDstW != dstW || scratch.colMap.size < dstW) {
            if (scratch.colMap.size < dstW) scratch.colMap = IntArray(dstW)
            val map = scratch.colMap
            for (x in 0 until dstW) {
                map[x] = ((x.toLong() * srcW / dstW).toInt()).coerceIn(0, srcW - 1) * 4
            }
            scratch.colMapSrcW = srcW
            scratch.colMapDstW = dstW
        }
        val colMap = scratch.colMap

        for (y in 0 until dstH) {
            val sy = ((y.toLong() * srcH / dstH).toInt()).coerceIn(0, srcH - 1)
            srcView.position(sy * srcRow)
            srcView.get(srcRowBuf, 0, srcRow)
            var di = 0
            for (x in 0 until dstW) {
                val si = colMap[x]
                dstRowBuf[di] = srcRowBuf[si]
                dstRowBuf[di + 1] = srcRowBuf[si + 1]
                dstRowBuf[di + 2] = srcRowBuf[si + 2]
                dstRowBuf[di + 3] = srcRowBuf[si + 3]
                di += 4
            }
            dst.put(dstRowBuf, 0, dstRow)
        }
        return true
    }

    private fun finishNormally() {
        if (stopped.getAndSet(true)) return
        playing = false
        logger.info("{} reached end of stream", debugLabel)
        onStreamEnd("", true)
    }

    private fun finishWithError(message: String) {
        if (stopped.getAndSet(true)) return
        playing = false
        logger.error("{} stream error: {}", debugLabel, message)
        onStreamEnd(message, false)
    }

    /**
     * 停掉解码线程并释放 native 资源。
     *
     * @param waitForThread true 时等解码线程真正退出后再释放。等的是必需的：
     *   解码线程正在 `decode()` 里持有 AVCodecContext，提前 free 就是释放后使用。
     */
    private fun stopPipeline(waitForThread: Boolean) {
        val prevVideo: NativeWorkerLease?
        val prevAudio: NativeWorkerLease?
        val prevReplayAudio: NativeWorkerLease?
        val orphanSolver: AndroidMediaCodecHwSolver?
        val orphanDemuxer: FfmpegDemuxer?
        val orphanAudioDemuxer: FfmpegDemuxer?
        val muxedDec: FfmpegAudioDecoder?
        val muxedOut: FfmpegAudioOutput?

        synchronized(stateLock) {
            stopped.set(true)
            sessionEpoch.incrementAndGet()
            prevVideo = videoLease
            videoLease = null
            decodeThread = null
            prevAudio = audioLease
            audioLease = null
            prevReplayAudio = replayAudioLease
            replayAudioLease = null
            audioThread = null

            orphanSolver = if (prevVideo == null) solver else null
            orphanDemuxer = if (prevVideo == null) demuxer else null
            orphanAudioDemuxer = if (prevAudio == null) audioDemuxer else null
            muxedDec = if (prevAudio == null) audioDecoder else null
            muxedOut = if (prevAudio == null && prevReplayAudio == null) audioOutput else null

            solver = null
            demuxer = null
            audioDemuxer = null
            audioDecoder = null
            audioOutput = null
            videoSnapshotMeta = null
        }

        // 先并行向所有在飞的 I/O 与线程发出中止信号，再逐个等待退出并在退出后释放。
        activeOpeningDemuxers.forEach { it.requestAbort() }
        prevVideo?.signalStop()
        prevAudio?.signalStop()
        prevReplayAudio?.signalStop()
        muxedOut?.abort()
        firstFrameLatch.countDown()

        prevAudio?.let {
            if (!it.stopAndClose(waitForThread, THREAD_JOIN_TIMEOUT_MS)) {
                logger.warn("{} audio worker {} outlived join timeout; close deferred to worker exit", debugLabel, it.name)
            }
        }
        prevReplayAudio?.let {
            if (!it.stopAndClose(waitForThread, THREAD_JOIN_TIMEOUT_MS)) {
                logger.warn("{} replay audio worker {} outlived join timeout; close deferred to worker exit", debugLabel, it.name)
            }
        }
        prevVideo?.let {
            if (!it.stopAndClose(waitForThread, THREAD_JOIN_TIMEOUT_MS)) {
                logger.warn("{} video worker {} outlived join timeout; close deferred to worker exit", debugLabel, it.name)
            }
        }
        if (muxedDec != null || muxedOut != null) {
            synchronized(muxedAudioLock) {
                runCatching { muxedDec?.close() }
                runCatching { muxedOut?.close() }
            }
        }
        runCatching { orphanSolver?.close() }
        runCatching { orphanDemuxer?.close() }
        runCatching { orphanAudioDemuxer?.close() }
    }

    private fun resetFirstFrameLatch() {
        // 每轮起播换一个新闩。老的闩若还有线程在 await，它会在自己的超时后自行返回，
        // 不需要（也不应该）在这里 countDown；否则上一轮的等待会被当成这一轮的成功。
        firstFrameLatch = java.util.concurrent.CountDownLatch(1)
    }

    override fun stop() {
        playing = false
        stopped.set(true)
        sessionEpoch.incrementAndGet()
        stopIncoming()
        stopPipeline(waitForThread = true)
        surface.clear()
        resetFps()
        replaying = false
        bridgeEdgeNanos = Long.MAX_VALUE
        replayRing.clear()
        pcmRing.clear()
    }

    override fun stopNow() {
        // 非阻塞快速中止：绝不在调用线程（可能是渲染/tick 线程）上 join 或释放原生上下文。
        // 真正的回收交给 controlExecutor 上的 doStop() -> stop() / cleanup()，或由各租约的
        // onWorkerExit() 在线程退出时完成。
        signalAllWorkersAbort()
        resetFps()
        replaying = false
        bridgeEdgeNanos = Long.MAX_VALUE
        replayRing.clear()
        pcmRing.clear()
    }

    override fun pauseNow() {
        // 非阻塞快速中止，避免 Render/tick 线程被网络 I/O 或 Thread.join 卡死。
        signalAllWorkersAbort()
    }

    private fun signalAllWorkersAbort() {
        val v: NativeWorkerLease?
        val a: NativeWorkerLease?
        val ra: NativeWorkerLease?
        val inc: NativeWorkerLease?
        val out: FfmpegAudioOutput?
        synchronized(stateLock) {
            playing = false
            stopped.set(true)
            incomingAborted.set(true)
            incomingActive = false
            sessionEpoch.incrementAndGet()
            v = videoLease
            a = audioLease
            ra = replayAudioLease
            inc = incomingLease
            out = audioOutput
        }
        firstFrameLatch.countDown()
        activeOpeningDemuxers.forEach { it.requestAbort() }
        v?.signalStop()
        a?.signalStop()
        ra?.signalStop()
        inc?.signalStop()
        out?.abort()
    }

    private fun resetFps() {
        fpsFrames = 0L
        fpsWindowStartNanos = 0L
        fpsValue = 0.0
        lastFrameGapNanos = 0L
        gapMinMs = 0L
        gapMaxMs = 0L
        gapSumMs = 0L
        gapCount = 0L
    }

    // ── Seek / 质量切换 ─────────────────────────────────────────────────────

    /**
     * Seek：重新打开解封装器并跳到目标位置。
     *
     * [FfmpegDemuxer] 没有实现 `av_seek_frame`，所以这里采用「重开 + 丢弃」策略：
     * 按字节率估算目标对应的包数并丢掉，这对 VOD 足够，对直播不适用。
     * 更彻底的做法是给 demuxer 加真正的 seek，已记在 README 的待办里。
     */
    override fun beginSeek(streamSet: ActiveStreams, offsetNanos: Long, lastQuality: Int): Boolean {
        // 先刷掉设备里已排队的音频：那些是 seek 之前的内容，留着就会先播几秒旧声音，
        // 而画面已经跳到新位置——比没有声音更难受。放在 stopPipeline 之前，
        // 是因为它依赖仍存活的 audioOutput 实例。
        runCatching { audioOutput?.flush() }
        val wasPlaying = isPlaying
        stopIncoming()
        stopPipeline(waitForThread = true)
        surface.clear()
        currentStreamSet = streamSet
        currentOffsetNanos = offsetNanos
        currentQuality = lastQuality
        if (!wasPlaying) {
            // 已停止/EOS 会话无法原地 seek：记录目标位置并返回 false，
            // 让上层（如 MediaPlayer.restartFromBeginning）改走完整 startStreams。
            clock.reset(offsetNanos)
            return false
        }
        return start(streamSet, offsetNanos, lastQuality)
    }

    /**
     * 质量切换：**并行预热**而不是硬切。
     *
     * live 的解码/渲染继续跑（旧分辨率的画面不停），同时在一条独立的预热通道里
     * 打开新流集合的解封装器 + 解码器，把新分辨率的帧放进 [incomingSurface]。
     * 渲染线程拿到第一帧后（[hasIncoming] + [updateIncomingFrame] 成功）调用
     * [promoteIncoming]，画面就不停顿地切到新分辨率。
     *
     * 预热在 live 不停的状态下启动失败（打不开源、没有可用后端）时保持 live
     * 不变、把预热清掉；调用方看 [hasIncoming] 为 false 就知道这次切换没成。
     * live 没在跑（已停、未起播）时退化为直接 [start]。
     */
    override fun beginQualitySwitch(streamSet: ActiveStreams, offsetNanos: Long, lastQuality: Int) {
        if (released.get()) return
        // 同一时刻只允许一条预热通道：被新的切换取代时，先弃掉上一条。
        stopIncoming()

        if (stopped.get() || solver == null) {
            // live 没在跑就没有「不动画面」的必要，直接硬启动。
            surface.clear()
            val ok = start(streamSet, offsetNanos, lastQuality)
            if (!ok) logger.warn("{} quality switch failed to restart", debugLabel)
            return
        }
        startIncoming(streamSet, offsetNanos, lastQuality)
    }

    /**
     * 启动预热通道：打开新流集合的解封装器 → 选解码后端 → 开解码器 → 起预热线程。
     *
     * 任何一步失败都只放弃预热（live 保持原样、继续播旧分辨率）；调用方通过
     * [hasIncoming] 为 false 得知「这次切换没成」。
     */
    private fun startIncoming(streamSet: ActiveStreams, offsetNanos: Long, lastQuality: Int) {
        val dm = openDemuxerWithBackups(
            stream = streamSet.currentVideo,
            audioOnly = false,
            isAborted = { released.get() || stopped.get() },
            label = "incoming demuxer",
        ) ?: return
        val codec = FfmpegCodec.fromName(FfmpegDemuxer.codecName(dm.videoCodecId))
        val selection = FfmpegCodecScheduler.selectBackend(
            codec, useHwAccel, noHardwareAccel = MediaDiagnostics.noHardwareAccel,
        ) ?: run {
            logger.warn("{} incoming: no FFmpeg backend for {}", debugLabel, codec)
            dm.close()
            return
        }
        val sv = openSolverWithFallback(dm, codec, selection) ?: run {
            logger.warn("{} incoming: all FFmpeg backends failed for {}", debugLabel, codec)
            dm.close()
            return
        }
        if (released.get() || stopped.get()) {
            sv.close()
            dm.close()
            return
        }
        val meta = VideoSnapshotMeta(
            width = dm.videoWidth,
            height = dm.videoHeight,
            codecName = FfmpegDemuxer.codecName(dm.videoCodecId),
            extradata = dm.videoExtradata(),
        )

        // 与 start 相同的 seek \/ 丢弃策略：av_seek_frame 只能定位到目标之前的关键帧，
        // 预热通道也要记住目标时刻，让 deliverIncomingFrame 丢掉到目标之间的那段。
        val discardFloor: Long
        if (offsetNanos > 0L) {
            val targetMicros = offsetNanos / 1_000L
            if (trackOpening(dm) { dm.seekTo(targetMicros) }) {
                sv.flush()
                discardFloor = targetMicros
            } else {
                logger.warn("{} incoming: seek to {}ns failed", debugLabel, offsetNanos)
                discardFloor = Long.MIN_VALUE
            }
        } else {
            discardFloor = Long.MIN_VALUE
        }
        if (released.get() || stopped.get()) {
            sv.close()
            dm.close()
            return
        }

        val lease = NativeWorkerLease(
            name = "incoming-$debugLabel",
            onAbort = { dm.requestAbort() },
            closeResources = {
                runCatching { sv.close() }
                runCatching { dm.close() }
            },
        )
        val thread = Thread({
            try {
                incomingDecodeLoop(lease, dm, sv)
            } catch (t: Throwable) {
                logger.warn("{} incoming decode loop threw {}: {}", debugLabel, t::class.simpleName, t.message)
                synchronized(stateLock) {
                    if (incomingLease === lease) incomingActive = false
                }
            } finally {
                lease.onWorkerExit()
            }
        }, "MediaPlayer-ffmpeg-incoming-$debugLabel")
        thread.isDaemon = true
        lease.attachThread(thread)

        val installed = synchronized(stateLock) {
            if (released.get() || stopped.get()) {
                false
            } else {
                incomingDemuxer = dm
                incomingSolver = sv
                incomingSnapshotMeta = meta
                incomingStreamSet = streamSet
                incomingQuality = lastQuality
                incomingExpectedW = 0
                incomingExpectedH = 0
                incomingDiscardBeforeMicros = discardFloor
                incomingPtsClockOffsetNanos = 0L
                incomingHasFrame = false
                incomingAborted.set(false)
                incomingSurface.clear()
                incomingLease = lease
                incomingThread = thread
                incomingActive = true
                true
            }
        }
        if (!installed) {
            sv.close()
            dm.close()
            return
        }
        thread.start()

        logger.info(
            "{} incoming: warming up quality {} ({}x{} decoder {})",
            debugLabel, lastQuality, dm.videoWidth, dm.videoHeight, sv.decoderName,
        )
    }

    private fun incomingDecodeLoop(
        lease: NativeWorkerLease,
        dm: FfmpegDemuxer,
        sv: AndroidMediaCodecHwSolver,
    ) {
        while (!lease.isStopRequested && !incomingAborted.get() && !released.get()) {
            when (val r = dm.readPacket()) {
                FfmpegDemuxer.Result.PACKET_READY -> {
                    if (lease.isStopRequested || incomingAborted.get() || released.get()) return
                    // readPacket() 的 PACKET_READY 一定属于视频流（音频会走 AUDIO_PACKET_READY）。
                    val view = dm.packetView()
                    val size = dm.packetSize()
                    val pts = dm.packetPtsMicros()
                    if (view != null) {
                        when (sv.decodePacket(
                            data = view,
                            size = size,
                            ptsMicros = pts,
                            targetWidth = incomingExpectedW,
                            targetHeight = incomingExpectedH,
                            isAborted = { lease.isStopRequested || incomingAborted.get() || released.get() },
                        ) { framePts ->
                            deliverIncomingFrame(lease, sv, framePts)
                        }) {
                            AndroidMediaCodecHwSolver.Result.FRAME_READY,
                            AndroidMediaCodecHwSolver.Result.NEED_MORE_INPUT -> Unit
                            AndroidMediaCodecHwSolver.Result.EOF -> {
                                if (!lease.isStopRequested) {
                                    logger.info("{} incoming reached EOF", debugLabel)
                                    synchronized(stateLock) { if (incomingLease === lease) incomingActive = false }
                                }
                                return
                            }
                            AndroidMediaCodecHwSolver.Result.ERROR -> {
                                if (!lease.isStopRequested) {
                                    logger.warn("{} incoming decode error: {}", debugLabel, sv.lastError)
                                    synchronized(stateLock) { if (incomingLease === lease) incomingActive = false }
                                }
                                return
                            }
                            AndroidMediaCodecHwSolver.Result.NOT_OPEN -> {
                                synchronized(stateLock) { if (incomingLease === lease) incomingActive = false }
                                return
                            }
                        }
                    }
                }
                FfmpegDemuxer.Result.AUDIO_PACKET_READY -> Unit // 预热通道不出声
                FfmpegDemuxer.Result.EOF -> {
                    synchronized(stateLock) { if (incomingLease === lease) incomingActive = false }
                    return
                }
                FfmpegDemuxer.Result.ERROR -> {
                    if (!lease.isStopRequested) {
                        logger.warn("{} incoming demux error: {}", debugLabel, dm.lastError)
                    }
                    synchronized(stateLock) { if (incomingLease === lease) incomingActive = false }
                    return
                }
                FfmpegDemuxer.Result.NOT_OPEN -> {
                    synchronized(stateLock) { if (incomingLease === lease) incomingActive = false }
                    return
                }
            }
        }
    }

    /**
     * 预热通道的帧交付：与 [deliverFrame] 相同地缩放 \/ 拷贝，但只进 [incomingSurface]，
     * 且不碰 live 的任何记账（replayRing、firstFrameLatch、fps 统计、外部 sink 都不动）。
     */
    private fun deliverIncomingFrame(
        lease: NativeWorkerLease,
        sv: AndroidMediaCodecHwSolver,
        ptsMicros: Long,
    ) {
        if (lease.isStopRequested || incomingAborted.get() || released.get()) return
        val floor = incomingDiscardBeforeMicros
        if (floor != Long.MIN_VALUE && ptsMicros != AndroidMediaCodecHwSolver.AV_NOPTS_VALUE &&
            ptsMicros < floor
        ) {
            return
        }
        if (floor != Long.MIN_VALUE && ptsMicros != AndroidMediaCodecHwSolver.AV_NOPTS_VALUE) {
            incomingDiscardBeforeMicros = Long.MIN_VALUE
        }

        val rawPtsNanos = if (ptsMicros == AndroidMediaCodecHwSolver.AV_NOPTS_VALUE) {
            FrameSurface.SHOW_NOW
        } else {
            ptsMicros * 1_000L
        }
        if (!incomingHasFrame && rawPtsNanos != FrameSurface.SHOW_NOW) {
            incomingPtsClockOffsetNanos = FfmpegVideoPacer.initialPtsOffset(rawPtsNanos, currentPacingNanos())
        }
        val ptsNanos = if (rawPtsNanos == FrameSurface.SHOW_NOW) {
            FrameSurface.SHOW_NOW
        } else {
            rawPtsNanos - incomingPtsClockOffsetNanos
        }
        if (incomingHasFrame && ptsNanos != FrameSurface.SHOW_NOW) {
            val present = FfmpegVideoPacer.awaitFrameSlot(
                alignedPtsNanos = ptsNanos,
                clockNanos = ::currentPacingNanos,
                isAborted = { lease.isStopRequested || incomingAborted.get() || released.get() },
            )
            if (!present) return
        }

        val src = sv.outputBgra() ?: return
        val srcW = sv.frameWidth
        val srcH = sv.frameHeight
        if (srcW <= 0 || srcH <= 0) return

        val ew = if (incomingExpectedW > 0) incomingExpectedW else srcW
        val eh = if (incomingExpectedH > 0) incomingExpectedH else srcH
        val frameSize = ew * eh * 4

        val spare = incomingSurface.takeOrAllocate(frameSize)
        spare.clear()
        try {
            if (srcW == ew && srcH == eh) {
                spare.put(src)
            } else {
                if (!scaleInto(src, srcW, srcH, spare, ew, eh, incomingScaleScratch)) return
            }
            spare.flip()
        } catch (t: Throwable) {
            logger.warn("{} incoming frame copy failed: {}", debugLabel, t.message)
            return
        }

        if (lease.isStopRequested || incomingAborted.get() || released.get()) return

        incomingSurface.present(spare, ptsNanos)
        if (!incomingHasFrame) {
            incomingHasFrame = true
            logger.info("{} incoming first frame delivered {}x{}", debugLabel, ew, eh)
        }
    }

    /** 弃掉正在进行的预热通道（不影响 live）：停线程、关 native、清面。 */
    private fun stopIncoming() {
        val prevLease: NativeWorkerLease?
        val orphanSolver: AndroidMediaCodecHwSolver?
        val orphanDemuxer: FfmpegDemuxer?
        synchronized(stateLock) {
            incomingAborted.set(true)
            incomingActive = false
            prevLease = incomingLease
            incomingLease = null
            incomingThread = null
            orphanSolver = if (prevLease == null) incomingSolver else null
            orphanDemuxer = if (prevLease == null) incomingDemuxer else null
            incomingSolver = null
            incomingDemuxer = null
            incomingSnapshotMeta = null
            incomingStreamSet = null
            incomingQuality = 0
            incomingExpectedW = 0
            incomingExpectedH = 0
            incomingDiscardBeforeMicros = Long.MIN_VALUE
            incomingPtsClockOffsetNanos = 0L
            incomingHasFrame = false
        }
        prevLease?.let {
            if (!it.stopAndClose(waitForThread = true, THREAD_JOIN_TIMEOUT_MS)) {
                logger.warn("{} incoming worker {} outlived join timeout; close deferred to worker exit", debugLabel, it.name)
            }
        }
        runCatching { orphanSolver?.close() }
        runCatching { orphanDemuxer?.close() }
        incomingSurface.clear()
    }

    /** 预热通道的 seek 丢弃下限（微秒）；[Long.MIN_VALUE] 表示无下限。 */
    @Volatile
    private var incomingDiscardBeforeMicros = Long.MIN_VALUE

    /**
     * 换音轨。
     *
     * FFmpeg 模式下音频由本会话承载（`FfmpegPcmSinks.isSupported` 恒为 true，
     * 所以 `FfmpegVideoOwnership.plan()` 不会拆出 libvlc 音频后端），因此这里必须真的
     * 重建音频通道——旧实现只写一行日志并返回 true，导致菜单里换了音轨、响的还是原来那条。
     *
     * 两条路径，由「音频 URL 是否与视频 URL 相同」决定：
     *  - **同一个容器**（muxed，或 MP4 内嵌多音轨）：音频随主 demuxer 走，无需重开输入。
     *    已经没有独立音频输入时它就是正确的选择，直接成功；
     *  - **独立音频 URL**（Bilibili DASH 把音频拆成单独一路）：为它新开一个纯音频
     *    [FfmpegDemuxer]，先定位到当前播放位置，再替换解码器与输出设备。
     *
     * 失败返回 `false`，让 [com.dreamdisplaysx.media.player.MediaPlayer] 回滚 `streams`
     * 并重试旧音轨——原实现无条件 `true` 正是「UI 说切了、实际没切」的根源。
     *
     * 调用发生在控制线程；[stopAudio] 会先 join 独立音频线程，再关解码器，
     * 因此不会与解码线程争用 native 上下文。
     */
    override fun restartAudio(streamSet: ActiveStreams, offsetNanos: Long, lastQuality: Int): Boolean {
        if (released.get() || stopped.get()) return false
        val videoDemuxer = demuxer
        val expectedEpoch = sessionEpoch.get()
        if (videoDemuxer == null) {
            // 还没起播（或已停止）时没有音频通道可换：如实拒绝，让上层回滚元数据。
            logger.warn("{} restartAudio: session not started", debugLabel)
            return false
        }

        val separateInput = FfmpegAudioSourcePolicy.isSeparateUrl(
            streamSet.currentVideo.url, streamSet.currentAudio.url,
        )

        val audioUrl = streamSet.currentAudio.url

        if (!separateInput) {
            // 音频与视频同属一个容器。主 demuxer 已有音频流时什么都不用做；
            // 之前若挂着独立音频输入，则要把它关掉、回到主 demuxer 的音频。
            if (audioDemuxer == null) {
                currentStreamSet = streamSet
                currentOffsetNanos = offsetNanos
                logger.info("{} restartAudio: audio already comes from the container", debugLabel)
                return true
            }
            stopAudio()
            currentStreamSet = streamSet
            currentOffsetNanos = offsetNanos
            if (videoDemuxer.audioStreamIndex < 0) {
                logger.warn("{} restartAudio: container has no audio stream, playing silently", debugLabel)
                return true
            }
            startAudio(videoDemuxer, isSeparateInput = false, offsetNanos, expectedEpoch)
            return audioOutput != null
        }

        val adm = openDemuxerWithBackups(
            stream = streamSet.currentAudio,
            audioOnly = true,
            isAborted = { released.get() || stopped.get() || sessionEpoch.get() != expectedEpoch },
            label = "restartAudio demuxer",
        ) ?: return false
        if (offsetNanos > 0L && !trackOpening(adm) { adm.seekTo(offsetNanos / 1_000L) }) {
            if (!adm.isAborted && !released.get() && !stopped.get() && sessionEpoch.get() == expectedEpoch) {
                logger.warn(
                    "{} restartAudio: audio seek to {}ns failed ({}); starting from the top",
                    debugLabel, offsetNanos, adm.lastError,
                )
            }
        }
        if (released.get() || stopped.get() || sessionEpoch.get() != expectedEpoch) {
            adm.close()
            return false
        }

        // 换掉旧音频：startAudio 内部先经 stopAudio() 租约化地安全停掉旧线程并释放旧资源，再装新租约。
        currentStreamSet = streamSet
        currentOffsetNanos = offsetNanos
        startAudio(adm, isSeparateInput = true, offsetNanos, expectedEpoch)
        if (audioOutput == null) {
            // 设备/解码器打不开：如实失败，让上层把选择回滚到原来那条。
            logger.warn("{} restartAudio: new audio track could not be started", debugLabel)
            return false
        }
        logger.info("{} restartAudio: switched to a separate audio input", debugLabel)
        return true
    }

    // ── 停靠 / 挂起 / 恢复 ──────────────────────────────────────────────────

    override fun canPark(): Boolean = true

    /**
     * 停靠：释放 native 资源但记住位置。
     *
     * 参数保留是为了满足契约；本实现不区分 `allowExternalProcess` / `retainBuffered`，
     * 因为没有外部进程，也没有值得保留的缓冲。
     */
    override fun suspend(allowExternalProcess: Boolean, retainBuffered: Boolean): Boolean {
        if (released.get()) return false
        parkedPosition = currentPacingNanos()
        parked.set(true)
        playing = false
        stopIncoming()
        stopPipeline(waitForThread = true)
        surface.clear()
        resetFps()
        logger.info("{} parked at {}ns", debugLabel, parkedPosition)
        return true
    }

    override fun resume() {
        if (released.get() || !parked.get()) return
        val streamSet = currentStreamSet ?: return
        val at = parkedPosition
        parked.set(false)
        parkedPosition = -1L
        val ok = start(streamSet, if (at >= 0L) at else currentOffsetNanos, currentQuality)
        if (!ok) logger.warn("{} resume failed", debugLabel)
    }

    override fun isParked(): Boolean = parked.get()

    override fun parkedPositionNanos(): Long? = parkedPosition.takeIf { parked.get() && it >= 0 }

    override fun repositionParked(nanos: Long) {
        if (parked.get() && nanos >= 0) parkedPosition = nanos
    }

    // ── 状态查询 ────────────────────────────────────────────────────────────

    /**
     * 播放位置（纳秒）。
     *
     * 两种情况，按优先级：
     *
     * 1. **有音频输出**：位置来自设备的已播字节计数（[FfmpegAudioOutput.positionNanos]）。
     *    这是唯一能真正对齐音画的位置来源——音频是连续流，设备自己按真实时钟推进，
     *    视频跟它走才不会漂。这也正是 libvlc 会话做的事（它从 `get_time` 取）。
     * 2. **没有音频输出**（静音源、或本平台无 PCM 设备）：退化为 [PlaybackClock]，
     *    在首帧时启动、seek 时重置。它比音频时钟粗，但没有第二个时钟可对齐。
     *
     * 之所以要区分而不是一律用挂钟：挂钟会在每次解码抖动、GC 停顿、窗口失焦时
     * 与真实播放进度偏离，而视频显示时刻是按这个数算的，偏离就直接表现为画面抖动。
     */
    override fun currentPacingNanos(): Long {
        val audio = audioOutput
        if (audio != null && audio.isActive) return audio.positionNanos()
        return clock.currentTime()
    }

    override fun activeBridgeEdgeNanos(): Long? =
        bridgeEdgeNanos.takeIf { it != Long.MAX_VALUE }

    // ── 音频 ────────────────────────────────────────────────────────────────

    /**
     * 应用音量。
     *
     * 与 libvlc 会话不同，这里**不需要** mute 与 volume 两个旋钮：那个双旋钮设计
     * 是为了绕过 libvlc「音量绑在 audio-output 实例上、每次重建就丢失」的缺陷。
     * 我们是直接把增益乘进 PCM，设备本身没有音量状态，因此 0 就是静音，且不会
     * 因为任何重建而失效。
     */
    override fun setVolume(volume: Double) {
        audioOutput?.setVolume(volume)
    }

    /**
     * 重新应用音量。本实现不需要「漂移修复」：增益乘在每个 PCM 块上，
     * 不存在被底层重建丢弃的可能。保留空实现以满足契约。
     */
    override fun verifyVolume() = Unit

    /** 暖轨道池是旧播放器的预开机制；FFmpeg 侧没有对应物。 */
    override fun setWarmAudioTracks(tracks: List<WarmTrack>) = Unit

    /**
     * 抓取最近解码出的 PCM，供回放 / 诊断使用。
     *
     * 本实现还没有 PCM 环形缓冲（回放通路整体未实现），返回 null 表示「不支持」，
     * 调用方据此跳过。不要改成返回空数组：那会让上层以为「抓到了 0 字节」。
     */
    override fun captureAudioPcm(maxNanos: Long): ByteArray? {
        if (replaying || !pcmRing.hasData) return null
        return pcmRing.tail(maxNanos)
    }

    // ── 回放（卸载/重现缓存与桥接） ──────────────────────────────────────────

    override fun captureVideoCacheSnapshot(): ByteArray? {
        if (replaying) return null
        val meta = videoSnapshotMeta ?: return null
        val ringBytes = replayRing.snapshot() ?: return null
        if (FfmpegCodec.fromName(meta.codecName) == FfmpegCodec.UNKNOWN) return null
        return runCatching {
            ReplaySnapshot.encode(
                width = meta.width,
                height = meta.height,
                codecName = meta.codecName,
                extradata = meta.extradata,
                ringSnapshot = ringBytes,
            )
        }.onFailure { logger.warn("{} capture snapshot failed: {}", debugLabel, it.message) }.getOrNull()
    }

    override fun startReplayVideoOnly(
        snapshot: ByteArray?, resume: Long, positionNanos: Long, audioPcm: ByteArray?,
    ): Boolean {
        if (released.get() || snapshot == null) return false
        val content = ReplaySnapshot.decode(snapshot) ?: run {
            logger.warn("{} replay snapshot malformed", debugLabel)
            return false
        }
        runCatching { audioOutput?.flush() }
        stopIncoming()
        stopPipeline(waitForThread = true)

        val codec = FfmpegCodec.fromName(content.codecName)
        if (codec == FfmpegCodec.UNKNOWN) return false
        val selection = FfmpegCodecScheduler.selectBackend(
            codec, useHwAccel, noHardwareAccel = MediaDiagnostics.noHardwareAccel,
        ) ?: return false
        val sv = AndroidMediaCodecHwSolver(
            width = content.width,
            height = content.height,
            decoderName = selection.decoderName,
            kind = selection.kind,
        )
        if (!sv.open(content.extradata)) {
            logger.warn("{} replay decoder open failed: {}", debugLabel, sv.lastError)
            sv.close()
            return false
        }
        val replayEpoch: Long
        synchronized(stateLock) {
            if (released.get()) {
                sv.close()
                return false
            }
            replayEpoch = sessionEpoch.incrementAndGet()
            solver = sv
            stopped.set(false)
            parked.set(false)
            parkedPosition = -1L
            discardBeforeMicros = Long.MIN_VALUE
            ptsClockOffsetNanos = 0L
            firstFrameFired = false
            resetFirstFrameLatch()
            clock.reset(resume)
            surface.clear()
            replaying = true
            bridgeEdgeNanos = positionNanos
            currentOffsetNanos = resume
        }
        startReplayAudio(audioPcm, resume, replayEpoch)
        if (!startReplayDecodeLoop(sv, content, replayEpoch)) {
            stopPipeline(waitForThread = true)
            replaying = false
            return false
        }
        synchronized(stateLock) {
            if (!stopped.get() && !released.get() && sessionEpoch.get() == replayEpoch) {
                playing = true
            }
        }

        val got = try {
            firstFrameLatch.await(FIRST_FRAME_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        val succeeded = got && firstFrameFired && !stopped.get() && !released.get() &&
            sessionEpoch.get() == replayEpoch
        if (!succeeded) {
            if (!got) {
                logger.error("{} replay first frame timeout ({}ms)", debugLabel, FIRST_FRAME_TIMEOUT_MS)
            }
            stopPipeline(waitForThread = true)
            replaying = false
            return false
        }
        logger.info(
            "{} replay started at {}ns ({} packets, live edge {}ns)",
            debugLabel, resume / 1_000_000L, content.packets.size, positionNanos / 1_000_000L,
        )
        return true
    }

    override fun attachLiveAfterReplay(streamSet: ActiveStreams, liveOffsetNanos: Long, lastQuality: Int): Boolean {
        if (released.get() || !replaying) {
            // 没有在回放：退回普通起播。
            return start(streamSet, liveOffsetNanos, lastQuality)
        }
        val dm = openDemuxerWithBackups(
            stream = streamSet.currentVideo,
            audioOnly = false,
            isAborted = { released.get() },
            label = "bridge demuxer",
        ) ?: return false
        val codec = FfmpegCodec.fromName(FfmpegDemuxer.codecName(dm.videoCodecId))
        val selection = FfmpegCodecScheduler.selectBackend(
            codec, useHwAccel, noHardwareAccel = MediaDiagnostics.noHardwareAccel,
        ) ?: run {
            logger.warn("{} bridge: no backend for {}", debugLabel, codec)
            dm.close()
            return false
        }
        val sv = openSolverWithFallback(dm, codec, selection) ?: run {
            dm.close()
            return false
        }
        if (released.get()) {
            sv.close()
            dm.close()
            return false
        }
        val meta = VideoSnapshotMeta(
            width = dm.videoWidth,
            height = dm.videoHeight,
            codecName = FfmpegDemuxer.codecName(dm.videoCodecId),
            extradata = dm.videoExtradata(),
        )

        // 先停回放线程：它持有旧的 solver，替换前必须让它退出。
        stopIncoming()
        stopPipeline(waitForThread = true)

        val attachEpoch: Long
        synchronized(stateLock) {
            if (released.get()) {
                sv.close()
                dm.close()
                return false
            }
            attachEpoch = sessionEpoch.incrementAndGet()
            stopped.set(false)
            parked.set(false)
            ptsClockOffsetNanos = 0L
            firstFrameFired = false
            clock.rebaseTo(liveOffsetNanos)
        }

        if (liveOffsetNanos > 0L) {
            val targetMicros = liveOffsetNanos / 1_000L
            if (trackOpening(dm) { dm.seekTo(targetMicros) }) {
                sv.flush()
                discardBeforeMicros = targetMicros
            } else {
                logger.warn("{} bridge: live seek to {}ns failed, playing from start", debugLabel, liveOffsetNanos)
                discardBeforeMicros = Long.MIN_VALUE
            }
        } else {
            discardBeforeMicros = Long.MIN_VALUE
        }
        if (released.get() || stopped.get() || sessionEpoch.get() != attachEpoch) {
            sv.close()
            dm.close()
            return false
        }

        val (audioDm, isSeparateAudio) = resolveAudioSource(streamSet, dm, liveOffsetNanos, attachEpoch)
        val installed = synchronized(stateLock) {
            if (released.get() || stopped.get() || sessionEpoch.get() != attachEpoch) {
                false
            } else {
                demuxer = dm
                solver = sv
                videoSnapshotMeta = meta
                currentStreamSet = streamSet
                currentOffsetNanos = liveOffsetNanos
                currentQuality = lastQuality
                playing = true
                // 桥接进行中：保存进度时取直播边沿，而不是回放画面的旧位置。
                bridgeEdgeNanos = liveOffsetNanos
                replaying = false
                true
            }
        }
        if (!installed) {
            if (isSeparateAudio) runCatching { audioDm.close() }
            sv.close()
            dm.close()
            return false
        }

        // 音频换回直播源（回放阶段是灌入的缓存 PCM）。
        startAudio(audioDm, isSeparateAudio, liveOffsetNanos, attachEpoch)
        if (!startDecodeLoop(dm, sv, attachEpoch)) {
            stopPipeline(waitForThread = true)
            return false
        }
        logger.info(
            "{} bridge: live attached at {}ns (replay bridge released)",
            debugLabel, liveOffsetNanos / 1_000_000L,
        )
        return true
    }

    // ── 拆除 ────────────────────────────────────────────────────────────────

    override fun cleanup() {
        if (!released.compareAndSet(false, true)) return
        synchronized(stateLock) {
            playing = false
            stopped.set(true)
            parked.set(false)
            replaying = false
            bridgeEdgeNanos = Long.MAX_VALUE
            sessionEpoch.incrementAndGet()
        }
        stopIncoming()
        stopPipeline(waitForThread = true)
        replayRing.clear()
        pcmRing.clear()
        // FrameSurface 持有 GPU 上传器，必须在渲染线程释放。
        renderExecutor.execute {
            surface.cleanup()
            // 质量切换会交换 live 与 incoming 两个上传面的引用，所以两个都要释放。
            incomingSurface.cleanup()
        }
    }

    private companion object {
        /**
         * 首帧等待上限。
         *
         * 取 10s 与 libvlc 会话一致：两者都是「起播是同步的，但首帧未必立刻到」，
         * 超时按失败处理，好让上层走错误路径而不是永远停在加载态。
         */
        const val FIRST_FRAME_TIMEOUT_MS = 10_000L

        /** 解码线程退出等待上限，防止 join 把控制线程永久挂住。 */
        const val THREAD_JOIN_TIMEOUT_MS = 5_000L

        /** 渲染线程在 promoteIncoming 等待预热线程退出的上限。 */
        const val PROMOTE_JOIN_TIMEOUT_MS = 2_000L

        /** 显示时刻选择的容差（40ms ≈ 25fps）。 */
        const val DISPLAY_SYNC_FRAME_NS = 40_000_000L

        /** 浏览器形状 UA，CDN 防盗链会拒绝默认 UA。 */
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0 Safari/537.36"

        /** 从 URL 反查需要的 Referer（Bilibili 等平台的防盗链）。 */
        fun refererFor(url: String): String? =
            runCatching { com.dreamdisplaysx.api.security.policy.MediaHosts.refererFor(url) }.getOrNull()
    }
}

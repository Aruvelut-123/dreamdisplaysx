package com.dreamdisplaysx.media.player

import com.dreamdisplaysx.util.log.DreamLog
import com.dreamdisplaysx.api.media.model.DreamMediaException
import com.dreamdisplaysx.api.media.model.FramePixelFormat
import com.dreamdisplaysx.api.media.model.StretchMode
import com.dreamdisplaysx.api.media.model.VideoQuality
import com.dreamdisplaysx.api.media.audio.service.AudioDspStage
import com.dreamdisplaysx.api.media.player.GpuTextureRef
import com.dreamdisplaysx.api.media.player.PlaybackEnvironment
import com.dreamdisplaysx.api.media.player.PlaybackHost
import com.dreamdisplaysx.api.media.stream.model.MediaStream
import com.dreamdisplaysx.api.media.source.model.SubtitleTrack
import com.dreamdisplaysx.api.security.policy.MediaHosts
import com.dreamdisplaysx.media.player.MediaPlayer.Companion.INIT_EXECUTOR
import com.dreamdisplaysx.media.player.events.PlayerEvents
import com.dreamdisplaysx.media.player.ffmpeg.FfmpegCodecScheduler
import com.dreamdisplaysx.media.player.ffmpeg.FfmpegPcmSinks
import com.dreamdisplaysx.media.player.ffmpeg.FfmpegSession
import com.dreamdisplaysx.media.player.managers.LibVlcSessionManager
import com.dreamdisplaysx.media.player.session.CompositeSession
import com.dreamdisplaysx.media.player.session.FfmpegVideoOwnership
import com.dreamdisplaysx.media.player.session.PlaybackSession
import com.dreamdisplaysx.media.player.managers.StatsReporter
import com.dreamdisplaysx.media.player.managers.WarmTrack
import com.dreamdisplaysx.media.player.pipeline.PlaybackClock
import com.dreamdisplaysx.media.player.policy.RetryPolicy
import com.dreamdisplaysx.media.player.preparation.MediaPreparationService
import com.dreamdisplaysx.media.player.preparation.PreparedMedia
import com.dreamdisplaysx.media.player.subtitle.SubtitleCue
import com.dreamdisplaysx.media.player.subtitle.SubtitleLoader
import com.dreamdisplaysx.media.player.subtitle.SubtitleTimeline
import com.dreamdisplaysx.media.player.cdn.CdnSpeedProbe
import com.dreamdisplaysx.media.player.stream.ActiveStreams
import com.dreamdisplaysx.media.player.stream.MediaStreamSelector
import com.dreamdisplaysx.media.player.util.MediaUtil
import com.dreamdisplaysx.media.player.util.daemon
import com.dreamdisplaysx.util.OsInfo
import com.dreamdisplaysx.media.runtime.security.MediaHostGuard
import java.nio.ByteBuffer
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages media playback lifecycle: stream selection, FFmpeg, playback state, error handling.
 */
class MediaPlayer(
    private val youtubeUrl: String,
    private val lang: String,
    private val host: PlaybackHost,
    private val env: PlaybackEnvironment,
    replayBootstrap: ReplayBootstrap? = null,
    private val audioStage: AudioDspStage? = null,
) {
    /** Generation captured at construction so queued EOS callbacks identify their source player. */
    private val playbackGeneration = host.playbackGeneration

    /** One-shot native packet-cache bootstrap for display reappearance (includes optional audio PCM). */
    data class ReplayBootstrap(val snapshot: ByteArray, val positionNanos: Long, val audioPcm: ByteArray? = null) {
        /** Cached resolved streams for fast reappear (null = skip / re-resolve). */
        var prepared: PreparedMedia? = null
    }

    companion object {
        /** Prevents new background media work during process shutdown. */
        fun shutdownBackgroundWork() {
            BACKGROUND_SHUTDOWN.set(true)
            RETRY_SCHEDULER.shutdownNow()
            INIT_EXECUTOR.shutdownNow()
        }

        /** Logger. */
        private val logger = DreamLog.of("MediaPlayer")

        /** Debug. */
        val DEBUG: Boolean = System.getProperty("dreamdisplaysx.debug")?.toBoolean() == true
                || System.getenv("DREAMDISPLAYSX_DEBUG").let { it == "1" || it.equals("true", ignoreCase = true) }

        /** Capture samples. */
        var captureSamples: Boolean = true

        /** Sampler counter. */
        internal val samplesIn = AtomicLong()

        /** Frames to GPU. */
        val framesToGpu = AtomicLong()

        /** Dropped frames. */
        val framesDropped = AtomicLong()

        /**
         * FFmpeg backend the most recently opened video pipe actually decodes with
         * (`"software"` or a hwaccel name like `"cuda"` / `"qsv"`). Exposed for the F3
         * debug overlay so "auto" shows what was really selected without checking logs.
         * Last-writer-wins across concurrent pipes; good enough for diagnostics.
         */
        val currentDecoder = AtomicReference("software")

        /** FFmpeg runtime version string for the debug overlay, or `null` until the runtime is installed. */
        val ffmpegRuntimeVersion: String?
            get() = com.dreamdisplaysx.media.player.ffmpeg.FfmpegNatives.runtimeVersion

        /** Max fetch retries. */
        private const val MAX_FETCH_RETRIES = 3

        /** How long the "applying quality" hint may stay up before it expires on its own. */
        private const val QUALITY_STATUS_MAX_NS = 30_000_000_000L

        /** Ignore a normal-EOS signal as a completed VOD when it happens well before this duration. */
        private const val EARLY_EOS_MIN_DURATION_NS = 15_000_000_000L

        /** Allow the final tail to be shorter than the duration without treating EOS as early. */
        private const val EARLY_EOS_TAIL_NS = 5_000_000_000L

        /**
         * Classifies a normal-EOS as an early death (retry candidate) rather than a genuine
         * completion. Package-private and side-effect free so the decision is unit-testable.
         *
         * A session that dies a few hundred milliseconds in with its duration still unresolved
         * (`durationNanos <= 0` — the resolver had not reported yet) used to fall through to the
         * "genuine completion" branch and fire the ended-pause / playlist advance: the new video
         * "played 0.5 s and paused itself". When the duration IS known, the original rule applies:
         * EOS is early when it is outside the tail and in the first 90 % of the media.
         */
        internal fun isEarlyEos(positionNanos: Long, durationNanos: Long): Boolean {
            if (durationNanos <= 0L) return positionNanos < EARLY_EOS_MIN_DURATION_NS
            return durationNanos > EARLY_EOS_MIN_DURATION_NS &&
                positionNanos < durationNanos - EARLY_EOS_TAIL_NS &&
                positionNanos * 10L < durationNanos * 9L
        }

        /**
         * When the user drags the seek bar past the very end of the video, clamp the target to this
         * many nanoseconds before the end; otherwise av_seek_frame may fail (or the first grab returns
         * EOF) and the player stalls or restarts from the beginning instead of playing the tail.
         */
        private const val SEEK_END_GUARD_NANOS = 500_000_000L

        /**
         * On reappearance, cached replay resumes this far before the saved position. Default 0 = zero rewind: the saved position itself is the resume point.
         */
        private val REPLAY_LEAD_NS: Long =
            (System.getProperty("dreamdisplaysx.replayLeadMs")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L) * 1_000_000L

        /** Thread counter. */
        private val INIT_THREAD_COUNTER = AtomicInteger()

        /**
         * Decides the cold-start offset for a VOD resume. A requested position parked at or beyond
         * [durationNanos - SEEK_END_GUARD_NANOS] (e.g. Flashback paused on the final frame) would
         * restart straight into EOS and look like an endless replay loop, so it is treated as
         * completed playback and restarted from 0. Live/unknown durations pass through unchanged.
         */
        internal fun resumeOffsetFor(offsetNanos: Long, durationNanos: Long): Long {
            if (durationNanos <= 0L) return offsetNanos
            val tailFloor = (durationNanos - SEEK_END_GUARD_NANOS).coerceAtLeast(0L)
            return if (offsetNanos >= tailFloor) 0L else offsetNanos
        }

        /**
         * True when [positionNanos] sits at or beyond [durationNanos - SEEK_END_GUARD_NANOS]: a VOD
         * tail position is a stale end-of-stream marker (persisted final position), not a live
         * playback position. Live/unknown durations are never stale. Used by timeline followers to
         * refuse chasing server targets parked in the tail.
         */
        fun isStaleTailPosition(positionNanos: Long, durationNanos: Long): Boolean {
            if (durationNanos <= 0L) return false
            return positionNanos >= (durationNanos - SEEK_END_GUARD_NANOS).coerceAtLeast(0L)
        }

        /** Set during client shutdown so no new resolve or retry can be submitted. */
        private val BACKGROUND_SHUTDOWN = AtomicBoolean(false)

        /**
         * Resolve executor. Sized above the core count on purpose: this work is almost entirely
         * spent blocked on the network, so a pool capped at 4 made the fifth display
         * in a room wait out an earlier resolve before its own could even start.
         */
        private val INIT_EXECUTOR: ExecutorService = Executors.newFixedThreadPool(
            Runtime.getRuntime().availableProcessors().coerceIn(4, 8),
        ) { r -> daemon(r, "MediaPlayer-init-${INIT_THREAD_COUNTER.incrementAndGet()}") }

        /** Shared timer for retry back-off delays, so waiting never occupies an [INIT_EXECUTOR] thread. */
        private val RETRY_SCHEDULER: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r -> daemon(r, "MediaPlayer-retry") }
    }

    /** Debug label. */
    private val debugLabel = "${host.uuid}/${Integer.toHexString(System.identityHashCode(this))}"

    /** Terminated? */
    private val terminated = AtomicBoolean(false)

    /** Released once [stop]'s teardown ([doStop]) has fully completed, for callers that must not
     *  overlap two native players on one display (Android TLS-destructor UAF, see LibVlcSessionManager). */
    private val stoppedLatch = java.util.concurrent.CountDownLatch(1)

    /** Restart pending? (set when a stall recovery is requested while one is already in progress). */
    private val restartPending = AtomicBoolean(false)

    /** Whether viewer requested pause (tracked separately from [state] to avoid race during initialize). */
    private val pauseRequested = AtomicBoolean(false)
    private val replaySeekTargetNanos = AtomicLong(Long.MIN_VALUE)
    private val replaySeekQueued = AtomicBoolean(false)

    /** Ended at the end of the stream? (used to avoid a stall recovery when the video side reaches EOS first). */
    private val endedAtEnd = AtomicBoolean(false)

    /** True from [changeAudioTrack] until the swap settles (promoted or gave up); drives a UI "loading" hint. */
    private val audioTrackSwitching = AtomicBoolean(false)

    /** True from [changeQuality] until the handoff settles (promoted, aborted, or restarted). */
    private val qualitySwitching = AtomicBoolean(false)

    /** When the in-flight quality switch began, so a missed settle path cannot pin the hint forever. */
    private val qualitySwitchStartedNanos = AtomicLong(0L)

    /** Clock for the current playback session; paused / parked sessions freeze the clock at the last position. */
    private val clock = PlaybackClock()

    /** Playback state. */
    private val state = AtomicReference(PlaybackState.IDLE)

    /** Replay bootstrap (if any) for fast reappear; cleared after use. */
    private val replayBootstrapRef = AtomicReference(replayBootstrap)

    /** Primed start position (if any) for the first live start; cleared after use. */
    private val primedStartPositionNanos = AtomicLong(-1L)

    /** Cached prepared streams from bootstrap (cleared after use). */
    private val preparedBootstrapRef = AtomicReference(replayBootstrap?.prepared)

    /** True once replay-only video is rendering, so [startStreams] attaches live instead of cold-starting. */
    private val replayVideoActive = AtomicBoolean(false)

    /** True when created from replay bootstrap (already positioned at saved time). */
    private val startedFromReplay = replayBootstrap != null

    /** Retry policy for stream fetches. */
    private val retryPolicy = RetryPolicy(MAX_FETCH_RETRIES)

    /** Player events. */
    private val events = PlayerEvents(
        onError = { e -> state.set(PlaybackState.ERROR); host.mediaError = e },
        onSeek = { target -> host.afterSeek(target) },
    )

    /** Debug stats. */
    private val stats = StatsReporter(
        debugLabel = debugLabel,
        pollCounters = {
            StatsReporter.Snapshot(
                samplesIn.getAndSet(0),
                framesToGpu.getAndSet(0),
                framesDropped.getAndSet(0)
            )
        },
        getPositionMs = { getCurrentTime() / 1_000_000L },
        isLive = { liveStream },
    )

    /** Guards [dispatchInitialize] so at most one resolve is ever in flight for this player. */
    private val initializing = AtomicBoolean(false)

    /** Set when a resolve was asked for while one was already running; runs exactly once afterward. */
    private val initQueued = AtomicBoolean(false)

    /** Session backend for this player. Typed as the contract, not the libvlc implementation, so a
     *  second backend (the FFmpeg demux/decode pipeline) can be dropped in without touching the
     *  ~37 call sites below. Replaced once by [switchToLibVlcFallback] when an FFmpeg session
     *  cannot start. */
    @Volatile
    private var sessionManager: PlaybackSession = createSession()

    /**
     * 按配置拼出本次播放的后端编排。
     *
     * 多数情况下这里只返回一个 libvlc 会话，行为和迁移前完全一致。只有 Android、开启了 FFmpeg
     * 视频管线、且允许硬解时，才会返回 `CompositeSession`：视频交给 FFmpeg，音频与主时钟仍由
     * libvlc 承担（判据与理由见 [FfmpegVideoOwnership]）。
     *
     * 两条后端的分工在这里就固定下来，而不是在运行期反复询问：后端一旦以"只出声音"启动，
     * 中途再切成"也出画面"需要重建 vmem 回调，那是重新打开一次媒体才能做到的事。
     */
    private fun createSession(): PlaybackSession {
        val plan = FfmpegVideoOwnership.plan(
            ffmpegRequested = env.config.ffmpegPipelineEnabled,
            isAndroid = OsInfo.isAndroid,
            hwAccelEnabled = env.config.useHwAccel,
            // 「有没有设备实现」，不是「能不能打开设备」——后者是运行期问题（无声卡、
            // 被独占、Pojav 的 JVM 没有 android.jar），由 FfmpegAudioOutput.open() 自己
            // 降级为静音，不该让编排回退到 libvlc（否则没有音频类的宿主永远用不上
            // FFmpeg 视频解码）。
            audioSinkAvailable = FfmpegPcmSinks.isSupported,
        )
        if (!plan.videoIsFfmpeg) {
            if (plan.isSplit) logger.warn("$debugLabel unsupported split plan: $plan")
            return createLibVlcSession()
        }

        if (!plan.isSplit) {
            // 视频和音频都在 FFmpeg：一个会话全包，不需要 CompositeSession。
            logger.info("$debugLabel video and audio will both be handled by FFmpeg")
            return FfmpegSession(
                debugLabel = debugLabel,
                clock = clock,
                renderExecutor = env.renderExecutor,
                uploaderFactory = env.uploaderFactory,
                useHwAccel = env.config.useHwAccel,
                onStreamEnd = ::handleStreamEnd,
                dspStage = audioStage,
            )
        }

        logger.info("$debugLabel video will be decoded by FFmpeg; audio and clock stay on libvlc")
        return CompositeSession(
            video = FfmpegSession(
                debugLabel = debugLabel,
                clock = clock,
                renderExecutor = env.renderExecutor,
                uploaderFactory = env.uploaderFactory,
                useHwAccel = env.config.useHwAccel,
                onStreamEnd = ::handleStreamEnd,
                dspStage = audioStage,
            ),
            // 只出声音：不装 vmem 回调，也不等首帧（那两件事都由视频后端负责）。
            audio = LibVlcSessionManager(
                debugLabel = "$debugLabel/audio",
                clock = clock,
                events = events,
                terminated = terminated,
                getTextureSize = { host.textureWidth to host.textureHeight },
                getStretchMode = { stretchMode },
                onStreamEnd = { stderr, normalEos -> handleAudioOnlyStreamEnd(stderr, normalEos) },
                onQualitySwitchAborted = { appliedAnyway -> handleQualitySwitchAborted(appliedAnyway) },
                renderExecutor = env.renderExecutor,
                uploaderFactory = env.uploaderFactory,
                gpuYuvActive = env.config.gpuYuvActive,
                useHwAccel = env.config.useHwAccel,
                audioStage = audioStage,
                videoSinkEnabled = false,
            ),
        )
    }

    /** A full libvlc session, used both by the default plan and as the FFmpeg start-failure fallback. */
    private fun createLibVlcSession(): LibVlcSessionManager =
        LibVlcSessionManager(
            debugLabel = debugLabel,
            clock = clock,
            events = events,
            terminated = terminated,
            getTextureSize = { host.textureWidth to host.textureHeight },
            getStretchMode = { stretchMode },
            onStreamEnd = ::handleStreamEnd,
            onQualitySwitchAborted = { appliedAnyway -> handleQualitySwitchAborted(appliedAnyway) },
            renderExecutor = env.renderExecutor,
            uploaderFactory = env.uploaderFactory,
            gpuYuvActive = env.config.gpuYuvActive,
            useHwAccel = env.config.useHwAccel,
            audioStage = audioStage,
        )

    /**
     * Replaces an FFmpeg-backed session with a plain libvlc one after its [PlaybackSession.start]
     * failed (native runtime missing, demuxer/decode chain exhausted, first-frame timeout).
     *
     * The failed session is torn down first so two native pipelines never own the same display.
     * Frame sinks and the current volume are carried over because they were configured before the
     * start attempt and the new session starts without them.
     *
     * @return true when the player now owns a libvlc session and the caller should retry the start
     */
    private fun switchToLibVlcFallback(): Boolean {
        if (sessionManager.backendName == "libvlc") return false
        logger.warn("$debugLabel FFmpeg session failed to start; falling back to libvlc")
        val sinks = Triple(popoutFrameSink, previewFrameSink, ambientLightSink)
        runCatching { sessionManager.stop() }
        runCatching { sessionManager.cleanup() }
        // The replacement is a brand-new session, so the FFmpeg codec scheduler must stop claiming
        // the pipeline is in use and the fallback must not be chosen again by the next start.
        FfmpegCodecScheduler.reset()
        val fallback = createLibVlcSession()
        fallback.popoutFrameSink = sinks.first
        fallback.previewFrameSink = sinks.second
        fallback.ambientLightSink = sinks.third
        fallback.setVolume(volume.currentEffective())
        sessionManager = fallback
        return true
    }

    /**
     * 拆分播放时，音频会话自己的结束事件。
     *
     * 它**不能**直接走 [handleStreamEnd]：音频轨道往往比视频短（Bilibili 的 DASH 音轨就是
     * 典型），音频先到头是常态而不是播放结束。转成正常结束会让视频刚播几秒就"播完了"。
     * 真正的结束由视频后端判定。
     */
    private fun handleAudioOnlyStreamEnd(stderr: String, normalEos: Boolean) {
        if (!normalEos) {
            logger.warn("$debugLabel audio backend reported an error: $stderr")
        } else if (MediaPlayer.DEBUG) {
            logger.debug("$debugLabel audio rendition reached its end (video continues)")
        }
    }

    private val controlExecutor = Executors.newSingleThreadExecutor { daemon(it, "MediaPlayer-ctrl") }
    private val initCallbacks = CopyOnWriteArrayList<() -> Unit>()
    private val initDrained = AtomicBoolean(false)

    @Volatile
    private var streams: ActiveStreams? = null

    @Volatile
    private var subtitleTracks: List<SubtitleTrack> = emptyList()

    @Volatile
    private var subtitleTrack: SubtitleTrack? = null

    @Volatile
    private var subtitleSecondaryTrack: SubtitleTrack? = null

    @Volatile
    private var subtitleCues: List<SubtitleCue> = emptyList()

    @Volatile
    private var subtitleSecondaryCues: List<SubtitleCue> = emptyList()

    @Volatile
    private var subtitleTimeline = SubtitleTimeline(emptyList())

    @Volatile
    private var subtitleSecondaryTimeline = SubtitleTimeline(emptyList())
    private val subtitlesEnabled = AtomicBoolean(false)
    private val subtitleFetchId = AtomicInteger(0)

    /**
     * Whether the Android FFmpeg MediaCodec backend should be attempted for this player.
     * Desktop builds always resolve to false (see [FfmpegCodecScheduler]), so no Android-only
     * class is ever touched there; the libvlc path stays the default everywhere else.
     */
    @Volatile
    private var ffmpegCodecEnabled: Boolean = false


    /**
     * The video URL actually handed to the decoder in the last [startStreams] — i.e. AFTER the CDN
     * mirror rewrite. Early-EOS penalization must target this host: [streams] still holds the
     * resolver's original URLs, so penalizing those would punish a host that never played.
     */
    @Volatile
    private var activeVideoUrl: String? = null

    @Volatile
    private var liveStream = false

    @Volatile
    private var seekable = false

    @Volatile
    private var durationHintNanos = 0L

    @Volatile
    private var lastQuality = 0

    @Volatile
    private var lastRequestedQuality = 0

    @Volatile
    private var pendingQualityRollback: QualityRollback? = null

    /** Frame sinks configured before the session started, carried across a libvlc fallback. */
    @Volatile
    private var popoutFrameSink: ((ByteBuffer, Int, Int, FramePixelFormat) -> Unit)? = null
    @Volatile
    private var previewFrameSink: ((ByteBuffer, Int, Int, FramePixelFormat) -> Unit)? = null
    @Volatile
    private var ambientLightSink: ((ByteBuffer, Int, Int, FramePixelFormat) -> Unit)? = null

    @Volatile
    private var stretchMode = StretchMode.LETTERBOX

    private val volume = VolumeController(env.config.defaultDisplayVolume) {
        sessionManager.setVolume(it)
    }

    private class QualityRollback(val previousStreams: ActiveStreams, val previousQuality: Int, val target: Int)

    init {
        // Show cached replay video immediately (network-free) so a reappearing display is instant,
        // in parallel with the live stream resolve happening on the init executor.
        replayBootstrap?.let { boot -> safeExecute { startReplayBootstrapVideo(boot) } }
        dispatchInitialize()
    }

    /** Resumes playback from the current seek position. No-op if already playing. */
    fun play() = safeExecute(::doPlay)

    /** Pauses playback, capturing the current position for later resume. */
    fun pause() = safeExecute(::doPause)

    /** True when the session can be parked warm (steady in-process-libav playback). Read from any thread. */
    fun canPark(): Boolean = isReady && sessionManager.canPark()

    /**
     * Parks the player warm while its display sits out of render distance: the decoder + audio line stay
     * open and idle (position frozen), so [unpark] resumes instantly with no re-resolve or cold-decode.
     * No-op (and the caller should fall back to a full stop) when the session is not parkable.
     */
    fun park() = safeExecute {
        sessionManager.suspend()
    }

    /** Resumes a [park]ed player from its frozen position. */
    fun unpark() = safeExecute {
        if (sessionManager.isParked()) {
            sessionManager.resume()
        }
    }

    /** Stops playback permanently; the instance must not be used after this call. */
    fun stop() {
        if (terminated.getAndSet(true)) return
        state.set(PlaybackState.STOPPED)
        // Stop the native players from THIS thread first: the control executor may be blocked
        // behind a slow media-attach task (a native input thread stuck on a throttled CDN edge),
        // which used to leave the old player's vout alive past awaitStopped()'s budget and let a
        // replacement player stack on top (two live players / two video setups on one display).
        // libvlc's player API is thread-safe; the queued doStop() below then finishes the
        // full teardown (buffers, stats, GPU surface) on the executor as usual.
        runCatching { sessionManager.stopNow() }
        val submitted = runCatching {
            controlExecutor.submit {
                try {
                    doStop()
                } finally {
                    stoppedLatch.countDown()
                    controlExecutor.shutdown()
                }
            }
        }.isSuccess
        if (!submitted) {
            daemon({
                try {
                    doStop()
                } finally {
                    stoppedLatch.countDown()
                }
            }, "MediaPlayer-stop").start()
        }
    }

    /**
     * Like [stop], but never blocks the calling thread: the native players are PAUSED synchronously
     * (cheap, immediately stops frame delivery) and the blocking native teardown runs on the control
     * executor (or a daemon worker). Use this from the client tick / render thread — [stop]'s
     * synchronous `libvlc_media_player_stop` waits on the input / vout / aout threads and can sit for
     * seconds behind a throttled CDN edge, which froze the game whenever a display was unloaded.
     */
    fun stopAsync() {
        if (terminated.getAndSet(true)) return
        state.set(PlaybackState.STOPPED)
        runCatching { sessionManager.pauseNow() }
        val submitted = runCatching {
            controlExecutor.submit {
                try {
                    doStop()
                } finally {
                    stoppedLatch.countDown()
                    controlExecutor.shutdown()
                }
            }
        }.isSuccess
        if (!submitted) {
            daemon({
                try {
                    doStop()
                } finally {
                    stoppedLatch.countDown()
                }
            }, "MediaPlayer-stop").start()
        }
    }

    /**
     * Blocks until [stop]'s teardown has fully completed, or [timeoutMs] elapses. Returns true when
     * the player is fully stopped (including a never-started player). On Android this is required
     * before creating a replacement player for the same display: overlapping native libvlc players
     * leave the previous one's VLC worker threads exiting against freed TLS state (SIGSEGV in
     * pthread_key_clean_all, libvlc.so+0xef7418).
     */
    fun awaitStopped(timeoutMs: Long = 5_000L): Boolean {
        if (!terminated.get()) return true
        return runCatching { stoppedLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    /** Seeks to an absolute position in nanos. [fire] triggers [DisplayScreen.afterSeek]. */
    fun seekTo(nanos: Long, fire: Boolean) = safeExecute { doSeek(nanos, fire) }

    /** Queues only the newest replay render target so slow rendering cannot build a seek backlog. */
    fun seekToLatest(nanos: Long) {
        if (!isReady || !seekable || terminated.get()) return
        replaySeekTargetNanos.set(nanos)
        if (replaySeekQueued.compareAndSet(false, true)) safeExecute {
            try {
                while (!terminated.get()) {
                    val target = replaySeekTargetNanos.getAndSet(Long.MIN_VALUE)
                    if (target == Long.MIN_VALUE) break
                    doSeek(target, false)
                }
            } finally {
                replaySeekQueued.set(false)
                if (replaySeekTargetNanos.get() != Long.MIN_VALUE) {
                    replaySeekQueued.set(false)
                    seekToLatest(replaySeekTargetNanos.get())
                }
            }
        }
    }

    /** Seeks [s] seconds relative to the current position. */
    fun seekRelative(s: Double) = safeExecute {
        if (!isReady || !seekable) return@safeExecute
        val max = (getDuration() - 1).coerceAtLeast(0)
        if (max <= 0) return@safeExecute
        doSeek((getCurrentTime() + (s * 1e9).toLong()).coerceIn(0, max), true)
    }

    /** Current playback position in nanos. Falls back to the frozen / seek offset when paused or not started. */
    fun getCurrentTime(): Long {
        sessionManager.parkedPositionNanos()?.let { return it }
        if (!isReady || !sessionManager.isPlaying) return clock.originNanos
        // libvlc is the authoritative clock: read the real stream position directly (µs -> ns).
        return sessionManager.currentPacingNanos()
    }

    /**
     * Position to save / resume from. Identical to [getCurrentTime] in normal playback, but while a replay -> live bridge
     * is active it prefers the parked or bridge-edge position instead.
     */
    fun getResumePositionNanos(): Long =
        sessionManager.parkedPositionNanos() ?: sessionManager.activeBridgeEdgeNanos() ?: getCurrentTime()

    /** Stream duration in nanos, or 0 for live streams. */
    fun getDuration(): Long = if (liveStream) 0L else durationHintNanos

    /** Delivered video FPS (frames actually displayed per second), for the debug label; 0 when idle. */
    fun currentVideoFps(): Double = sessionManager.currentVideoFps

    /** Frame-interval summary "min/avg/max ms" of vout displays; null when no frames yet. */
    fun frameIntervalInfo(): String? = sessionManager.frameIntervalInfo()

    /**
     * Compact description of the currently-playing video stream (codec / resolution / source frame
     * rate), for the F3 debug screen — e.g. "avc1.640028 · 1080p · 60fps". Null when no stream is
     * active. Useful to tell whether a slow delivered FPS is a codec problem (AV1/HEVC soft-decoding
     * vs H.264) rather than a rendering issue.
     */
    fun currentStreamInfo(): String? {
        val v = streams?.currentVideo ?: return null
        val parts = buildList {
            if (!v.codec.isNullOrBlank()) add(v.codec)
            v.height?.let { add("${it}p") }
            v.fps?.let { add(if (it >= 50) "${it.toInt()}fps" else "${it.toInt()}fps") }
        }
        return if (parts.isEmpty()) null else parts.joinToString(" ")
    }

    /** Primes the first live start offset before initialization opens the decoder. */
    fun primeStartPosition(nanos: Long) {
        if (nanos >= 0L && !sessionManager.isPlaying) primedStartPositionNanos.set(nanos)
    }

    /** True when this player resumed from a cached replay bootstrap (already positioned at the saved time). */
    fun isResumingFromReplay(): Boolean = startedFromReplay

    /**
     * Runs [callback] immediately if already initialized, otherwise queues it for when
     * initialization completes. The callback is called on the init thread.
     */
    fun whenInitialized(callback: () -> Unit) {
        if (initDrained.get() || isReady) {
            callback(); return
        }
        initCallbacks.add(callback)
        if ((initDrained.get() || isReady) && initCallbacks.remove(callback)) callback()
    }

    /**
     * Returns true if the stream is a live stream. Livestreams start playing immediately
     * and may not support seeking. Not always perfectly reliable.
     */
    fun isLive(): Boolean = liveStream

    /** Returns true if the stream supports seeking. */
    fun canSeek(): Boolean = isReady && seekable

    /** Returns true once active playback is advancing (first frame arrived, not paused / parked). */
    fun isClockRunning(): Boolean =
        sessionManager.isPlaying && !sessionManager.isParked() && clock.isRunning

    /** Connects or disconnects the popout window sink. Pass null to detach. */
    fun setPopoutSink(sink: ((ByteBuffer, Int, Int, FramePixelFormat) -> Unit)?) {
        popoutFrameSink = sink
        sessionManager.popoutFrameSink = sink
    }

    /** Connects or disconnects the display menu preview sink. Pass null to detach. */
    fun setPreviewSink(sink: ((ByteBuffer, Int, Int, FramePixelFormat) -> Unit)?) {
        previewFrameSink = sink
        sessionManager.previewFrameSink = sink
    }

    /** Connects or disconnects the optional ambient-light sampler. Pass null to detach. */
    fun setAmbientLightSink(sink: ((ByteBuffer, Int, Int, FramePixelFormat) -> Unit)?) {
        ambientLightSink = sink
        sessionManager.ambientLightSink = sink
    }

    /** True once the first decoded frame is ready for GPU upload. */
    fun textureFilled(): Boolean = sessionManager.textureFilled()

    /** Discards any ready raw frame so the renderer will not show stale content after a timeline jump. */
    fun clearFrame() = sessionManager.clearFrame()

    /**
     * Uploads latest decoded frame to texture (render thread only).
     */
    fun updateFrame(texture: GpuTextureRef, w: Int, h: Int): Boolean =
        sessionManager.updateFrame(texture, w, h)

    /** Uploads the latest planar I420 frame into the three plane textures. Returns true if uploaded. Render thread only. */
    fun updateFramePlanar(y: GpuTextureRef, u: GpuTextureRef, v: GpuTextureRef, w: Int, h: Int): Boolean =
        sessionManager.updateFramePlanar(y, u, v, w, h)

    /** True while a parallel quality switch is warming up the new resolution. */
    fun hasIncomingVideo(): Boolean = sessionManager.hasIncoming()

    /** Uploads the latest incoming (quality-switch) frame to [texture]. Returns true if uploaded. Render thread only. */
    fun updateIncomingFrame(texture: GpuTextureRef, w: Int, h: Int): Boolean =
        sessionManager.updateIncomingFrame(texture, w, h)

    /** Uploads the latest incoming planar I420 frame into the staged plane textures. Returns true if uploaded. */
    fun updateIncomingFramePlanar(y: GpuTextureRef, u: GpuTextureRef, v: GpuTextureRef, w: Int, h: Int): Boolean =
        sessionManager.updateIncomingFramePlanar(y, u, v, w, h)

    /** Promotes the warmed-up quality-switch channel to live; returns false if it was already aborted. */
    fun promoteIncomingVideo(): Boolean {
        val promoted = sessionManager.promoteIncoming()
        if (promoted) {
            pendingQualityRollback = null // The staged quality switch committed successfully
            qualitySwitching.set(false)
        }
        return promoted
    }

    /**
     * Reverts quality metadata if handoff fails (unblocks re-requesting same quality).
     */
    private fun handleQualitySwitchAborted(appliedAnyway: Boolean) {
        host.cancelQualityHandoff()
        qualitySwitching.set(false)
        val rollback = pendingQualityRollback
        pendingQualityRollback = null
        if (rollback == null || appliedAnyway) return
        streams = rollback.previousStreams
        lastQuality = rollback.previousQuality
        host.videoContentAspect = rollback.previousStreams.currentVideo.contentAspect()
        host.videoContentHeight = rollback.previousStreams.currentVideo.height ?: 0
        if (lastRequestedQuality == rollback.target) lastRequestedQuality = rollback.previousQuality
    }

    /** Sets the user-controlled volume (0.0–2.0). Distance attenuation is applied on top. */
    fun setVolume(volume: Float) = this.volume.setUserVolume(volume)

    /**
     * Seeds volume up-front (before audio starts) to avoid loud burst on reappear.
     */
    fun primeVolume(userVolume: Float, distance: Double, maxRadius: Double) {
        volume.setUserVolume(userVolume)
        volume.updateAttenuation(distance, maxRadius)
    }

    /** Sets how the video frame is scaled to fit the display (stretch / letterbox / crop). */
    fun setStretchMode(mode: StretchMode) {
        stretchMode = mode
    }

    /** Returns subtitle renditions discovered by the resolver for the current stream. */
    fun getAvailableSubtitleTracks(): List<SubtitleTrack> = subtitleTracks

    /** Language of the selected primary subtitle, or null when subtitles are off. */
    fun getCurrentSubtitleLang(): String? = subtitleTrack?.language

    /** Stable selection key for the selected primary subtitle rendition. */
    fun getCurrentSubtitleSelectionKey(): String? = subtitleTrack?.selectionKey

    /** Language of the optional secondary subtitle used for bilingual rendering. */
    fun getCurrentSubtitleSecondaryLang(): String? = subtitleSecondaryTrack?.language

    /** Stable key of the optional secondary subtitle rendition. */
    fun getCurrentSubtitleSecondarySelectionKey(): String? = subtitleSecondaryTrack?.selectionKey

    /** True while a subtitle track is enabled for this viewer. */
    fun isSubtitlesEnabled(): Boolean = subtitlesEnabled.get()

    /** Selects one subtitle language, or disables subtitle rendering when [language] is null/blank. */
    fun setSubtitleTrack(language: String?) = setSubtitleTracks(language, null)

    /** Selects primary and optional secondary subtitle languages for bilingual rendering. */
    fun setSubtitleTracks(primaryLanguage: String?, secondaryLanguage: String?) {
        val primary = primaryLanguage?.trim()?.takeIf { it.isNotEmpty() }
        if (primary == null) {
            subtitlesEnabled.set(false)
            subtitleTrack = null
            subtitleSecondaryTrack = null
            subtitleCues = emptyList()
            subtitleSecondaryCues = emptyList()
            subtitleTimeline = SubtitleTimeline(emptyList())
            subtitleSecondaryTimeline = SubtitleTimeline(emptyList())
            subtitleFetchId.incrementAndGet()
            return
        }
        val selected = subtitleTracks.firstOrNull { it.matchesPreference(primary) }
        if (selected == null) {
            subtitlesEnabled.set(false)
            subtitleTrack = null
            subtitleSecondaryTrack = null
            subtitleCues = emptyList()
            subtitleSecondaryCues = emptyList()
            subtitleTimeline = SubtitleTimeline(emptyList())
            subtitleSecondaryTimeline = SubtitleTimeline(emptyList())
            subtitleFetchId.incrementAndGet()
            return
        }
        val secondary = secondaryLanguage?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { wanted -> subtitleTracks.firstOrNull { it.matchesPreference(wanted) } }
            ?.takeIf { it.selectionKey != selected.selectionKey }
        subtitlesEnabled.set(true)
        if (selected == subtitleTrack && secondary == subtitleSecondaryTrack && subtitleCues.isNotEmpty()) return
        subtitleTrack = selected
        subtitleSecondaryTrack = secondary
        subtitleCues = emptyList()
        subtitleSecondaryCues = emptyList()
        subtitleTimeline = SubtitleTimeline(emptyList())
        subtitleSecondaryTimeline = SubtitleTimeline(emptyList())
        val requestId = subtitleFetchId.incrementAndGet()
        INIT_EXECUTOR.submit {
            val primaryCues = fetchSubtitleCues(selected, requestId)
            val secondaryCues = secondary?.let { fetchSubtitleCues(it, requestId) }.orEmpty()
            if (!terminated.get() && subtitleFetchId.get() == requestId) {
                subtitleCues = primaryCues
                subtitleSecondaryCues = secondaryCues
                subtitleTimeline = SubtitleTimeline(primaryCues)
                subtitleSecondaryTimeline = SubtitleTimeline(secondaryCues)
            }
        }
    }

    /** Current subtitle line for the playback clock, including the optional bilingual line. */
    fun getCurrentSubtitleText(): String? {
        if (!subtitlesEnabled.get()) return null
        val position = getCurrentTime()
        return listOfNotNull(
            subtitleTimeline.textAt(position),
            subtitleSecondaryTimeline.textAt(position),
        ).distinct().joinToString("\n").takeIf { it.isNotBlank() }
    }

    private fun fetchSubtitleCues(track: SubtitleTrack, requestId: Int): List<SubtitleCue> = runCatching {
        SubtitleLoader().load(track.url) { terminated.get() || subtitleFetchId.get() != requestId }
    }.onFailure { error ->
        logger.debug("$debugLabel subtitle fetch failed for ${track.language}: ${error.message}")
    }.getOrDefault(emptyList())

    /** Returns the list of available video quality levels (in pixels) for the current stream. */
    fun getAvailableQualities(): List<Int> {
        // Premium members unlock 4K; non-premium tops out at 1080p (Bilibili's platform cap for
        // free accounts). 60fps is gated the same way via preferFps60 below.
        val cap = if (env.config.isPremium) 2160 else 1080
        return streams?.availableVideo.orEmpty().asSequence()
            .mapNotNull { it.height }
            .filter { it <= cap }
            .distinct().sorted().toList()
    }

    /**
     * Switches to [quality]. [userInitiated] only controls whether the change is worth reporting through
     * [isApplyingQuality]: the automatic distance ladder and settings restores re-push quality on their
     * own and must stay silent, since the viewer never asked for anything.
     */
    fun setQuality(quality: VideoQuality, userInitiated: Boolean = false) =
        safeExecute { changeQuality(quality, userInitiated) }

    /** Returns every selectable audio rendition, retaining same-language named tracks. */
    fun getAvailableAudioTracks(): List<MediaStream> {
        val audio = streams?.availableAudio?.filter { !it.type.hasVideo } ?: return emptyList()
        return audio.distinctBy { it.audioSelectionKey }
    }

    /** URL of the currently-playing audio track for UI highlighting (null before stream resolves). */
    fun getCurrentAudioTrack(): String? {
        val current = streams?.currentAudio ?: return null
        return getAvailableAudioTracks()
            .firstOrNull { it.audioSelectionKey == current.audioSelectionKey || it.url == current.url }?.url
            ?: current.url
    }

    /** Switches the active audio track to the one identified by [trackUrl]. */
    fun setAudioTrack(trackUrl: String) = safeExecute { changeAudioTrack(trackUrl) }

    /** True while a [setAudioTrack] switch is in flight; the actual audio can lag the UI selection by a few seconds. */
    fun isSwitchingAudioTrack(): Boolean = audioTrackSwitching.get()

    /**
     * True while a [setQuality] change is still being applied: the new resolution decodes in a second
     * channel and only replaces the picture once its first frame lands, so the switch outlives the click.
     */
    fun isApplyingQuality(): Boolean {
        if (!qualitySwitching.get()) return false
        // Every settle path below clears the flag, but a hint stuck on forever would be worse than one
        // that disappears early, so it also expires on its own.
        if (System.nanoTime() - qualitySwitchStartedNanos.get() > QUALITY_STATUS_MAX_NS) {
            qualitySwitching.set(false)
            return false
        }
        return true
    }

    /** Marks a quality change as in flight (see [isApplyingQuality]). */
    private fun beginQualityStatus() {
        qualitySwitchStartedNanos.set(System.nanoTime())
        qualitySwitching.set(true)
    }

    /** Reopens the current stream without changing URL/quality; used when render backend requirements change. */
    fun restartVideoPipeline() = safeExecute {
        val ss = streams ?: return@safeExecute
        logger.info("$debugLabel restartVideoPipeline() called (t={}ms, live={}).", getCurrentTime() / 1_000_000L, liveStream)
        if (isPausedWarm()) freezePausedWarmSession()
        val pos = if (liveStream) 0L else getCurrentTime()
        env.renderExecutor.execute {
            host.reloadTexture()
            safeExecute {
                if (sessionManager.isPlaying && !sessionManager.isParked()) startStreams(ss, pos)
                else clock.moveTo(pos)
            }
        }
    }

    /** Captures the active native LAV packet-ring snapshot (whole window), if the live channel has one. */
    fun captureReplaySnapshot(): ByteArray? = sessionManager.captureVideoCacheSnapshot()

    /** Captures the recent PCM window (matching the replay video lead) for the reappearance audio bridge. */
    fun captureReplayAudio(): ByteArray? = sessionManager.captureAudioPcm(REPLAY_LEAD_NS)

    /**
     * Captures resolved streams for fast reappear (null for live streams or before init).
     */
    fun capturePreparedMedia(): PreparedMedia? {
        if (liveStream) return null
        val ss = streams ?: return null
        return PreparedMedia(ss, liveStream, seekable, durationHintNanos)
    }

    /**
     * Raw stream URL for scrub-preview extraction (null for live or unresolved).
     *
     * Scrub thumbnails are tiny (256x144) and only need a still frame, so the LOWEST available
     * quality (at most 360p) is used instead of the currently-playing stream: a 360p stream has
     * far smaller fragments, so every seek loads and decodes much faster than seeking a 4K master
     * stream. H.264 (avc) renditions are preferred over AV1/HEVC within that band — the extractor
     * decodes with SOFTWARE (no stale-GPU-surface risk), and software AV1/HEVC on a CPU-bound
     * machine is far too slow to reach the seek target within the extraction budget (every scrub
     * then times out). Falls back to the lowest available quality when no H.264 360p (or lower)
     * rendition exists.
     */
    fun capturedStreamRawUrl(): String? {
        val pm = capturePreparedMedia() ?: return null
        val videos = pm.streamSet.availableVideo
        // Align the scrub rendition's CDN host to the playing stream's mirror: secondary renditions
        // skip CdnSpeedProbe, so the raw URL often points at a slow edge and every scrub-preview
        // seek timed out ("ScrubSession: frame timeout") before the extractor's budget expired.
        val playingUrl = pm.streamSet.currentVideo?.url
        return CdnSpeedProbe.alignSecondaryRenditionHost(scrubStreamOf(videos).url, playingUrl)
    }

    /**
     * Whether the scrub-preview stream uses decode-forward seek path (mirrors
     * [capturedStreamRawUrl]'s chosen low-quality stream).
     */
    fun capturedStreamSeeksByDecoding(): Boolean {
        val pm = capturePreparedMedia() ?: return false
        val videos = pm.streamSet.availableVideo
        return scrubStreamOf(videos).seekByDecoding
    }

    /** Picks the scrub stream: H.264 at ≤360p first, then any ≤360p, then the lowest rendition. */
    private fun scrubStreamOf(videos: List<com.dreamdisplaysx.api.media.stream.model.MediaStream>): com.dreamdisplaysx.api.media.stream.model.MediaStream {
        fun isH264(s: com.dreamdisplaysx.api.media.stream.model.MediaStream): Boolean =
            s.codec?.lowercase()?.let { c ->
                c.contains("h264") || c.contains("avc") || c.contains("264")
            } == true
        return videos
            .filter { val h = it.height; h != null && h <= 360 && isH264(it) }
            .minByOrNull { it.height ?: Int.MAX_VALUE }
            ?: videos
                .filter { val h = it.height; h != null && h <= 360 }
                .minByOrNull { it.height ?: Int.MAX_VALUE }
            ?: videos.minByOrNull { it.height ?: Int.MAX_VALUE }
            ?: videos.first()
    }

    /**
     * Updates distance-based volume attenuation (call every tick from game thread).
     */
    fun tick(distance: Double, maxRadius: Double) {
        if (!isReady) return
        volume.updateAttenuation(distance, maxRadius)
        // libvlc can silently rebuild its audio output (each DASH fragment seek does) and lose the
        // mixer level we set; verifyVolume restores it, rate-limited internally to once per second.
        sessionManager.verifyVolume()
    }

    /**
     * Submits initialize to [INIT_EXECUTOR], guarded so only one resolve is in flight.
     */
    private fun dispatchInitialize(coalesce: Boolean = false) {
        if (terminated.get() || BACKGROUND_SHUTDOWN.get()) return
        if (!initializing.compareAndSet(false, true)) {
            if (coalesce) initQueued.set(true)
            return
        }
        runCatching { INIT_EXECUTOR.submit {
            try {
                if (!terminated.get() && !BACKGROUND_SHUTDOWN.get()) initialize()
            } finally {
                initializing.set(false)
                if (initQueued.compareAndSet(true, false)) dispatchInitialize()
            }
        } }
    }

    /**
     * Resolves stream, updates metadata, fires callbacks (or marks error).
     */
    private fun initialize() {
        state.set(PlaybackState.INITIALIZING)
        runCatching {
            val prepared = preparedBootstrapRef.getAndSet(null)
                ?: MediaPreparationService.prepare(youtubeUrl, lang, host.quality, env)

            if (terminated.get()) return

            prepared.also {
                liveStream = it.isLive
                seekable = it.isSeekable
                durationHintNanos = it.durationNanos
                streams = it.streamSet
                val previousSubtitle = subtitleTrack?.selectionKey
                val previousSecondarySubtitle = subtitleSecondaryTrack?.selectionKey
                subtitleTracks = it.subtitleTracks
                if (subtitlesEnabled.get() && previousSubtitle != null) {
                    setSubtitleTracks(previousSubtitle, previousSecondarySubtitle)
                }
                lastQuality = MediaStreamSelector.parseQuality(it.streamSet.currentVideo)
                host.videoContentAspect = it.streamSet.currentVideo.contentAspect()
                host.videoContentHeight = it.streamSet.currentVideo.height ?: 0
            }

            if (DEBUG) {
                logger.debug(
                    "{} video={} audio={}",
                    debugLabel,
                    prepared.streamSet.currentVideo,
                    prepared.streamSet.currentAudio
                )
                logger.debug("$debugLabel live=$liveStream seekable=$seekable dur=$durationHintNanos")
                stats.start()
            }

            // One-shot consumption: a primed resume position (early-EOS retry, pre-start seek)
            // must not leak into later initializations.
            val primed = primedStartPositionNanos.getAndSet(-1L).takeIf { it >= 0L } ?: 0L
            val requestedOffset = replayBootstrapRef.get()?.positionNanos ?: primed
            // Apply the same VOD tail guard to every cold-start source, including replay and
            // early-EOS recovery bootstrap offsets, rather than only the doPlay() path.
            val initialOffset = resumeOffsetFor(requestedOffset, durationHintNanos)
            if (initialOffset != requestedOffset) {
                logger.info("$debugLabel Ignoring stale initial tail resume at {}ms of {}ms; starting from 0ms.",
                    requestedOffset / 1_000_000L, durationHintNanos / 1_000_000L)
            }

            safeExecute { if (!terminated.get()) startStreams(prepared.streamSet, initialOffset) }
        }.onSuccess {
            drainInitCallbacks(run = true)
        }.onFailure { e ->
            logger.error("$debugLabel Initialization failed: ${e.message}.")
            state.set(PlaybackState.ERROR)
            host.mediaError = e as? DreamMediaException
                ?: DreamMediaException.Unknown(
                    e.message ?: "initialization failed",
                    e
                )
            drainInitCallbacks(run = false)
        }
    }

    /**
     * Starts session manager (control executor thread only).
     */
    private fun startStreams(streamSet: ActiveStreams, offsetNanos: Long) {
        if (terminated.get()) return
        logger.info("$debugLabel startStreams() cold start (t={}ms, live={}).", offsetNanos / 1_000_000L, liveStream)
        if (pauseRequested.get()) {
            // Paused while this was being resolved: honor that rather than starting under the viewer
            logger.debug("$debugLabel Start skipped: playback was paused while the media was being prepared.")
            state.set(PlaybackState.PAUSED)
            // Keep the offset for the upcoming resume so it doesn't restart at 0.
            primedStartPositionNanos.set(offsetNanos)
            return
        }
        endedAtEnd.set(false)
        // Replay-only video may already be on screen (started at construction): attach the live source
        // and hand off by PTS instead of cold-starting, so the picture never blanks.
        val bootstrap = replayBootstrapRef.getAndSet(null)
        logger.debug(
            "$debugLabel [reappear] startStreams offset=${"%.1f".format(offsetNanos / 1_000_000.0)}ms " +
                    "replayActive=${replayVideoActive.get()} bootstrap=${bootstrap != null} live=$liveStream",
        )
        if (replayVideoActive.get() && bootstrap != null && !liveStream) {
            if (attachLiveToReplay(streamSet, bootstrap.positionNanos)) return
            logger.debug("$debugLabel [reappear] attachLiveToReplay failed; falling back to cold start.")
            replayVideoActive.set(false) // Attach failed: fall through to a normal cold start
        }
        // A full restart decodes at the current texture's dimensions, so any staged quality handoff
        // (which expects new dimensions) would never match and must be dropped to avoid a frozen frame.
        host.cancelQualityHandoff()
        // CDN speed probe: test all candidate CDN hosts and reorder streams so the fastest
        // edge is used first, reducing the chance of stall-driven failover during playback.
        // Bandwidth measurement (256 KB Range) is used for Bilibili mirror URLs; the fallback
        // TTFB latency probe runs for other platforms.  Credits: based on PiliPlus's CDN
        // mirror-selection and speed-test approach.
        val (probedVideo, probedAudio) = CdnSpeedProbe.reorderForPlayback(
            streamSet.currentVideo, streamSet.currentAudio,
            preferredMirrorHost = env.config.bilibiliCdnMirror,
            authReferer = MediaHosts.refererFor(streamSet.currentVideo?.url ?: ""),
        )
        val probedStreamSet = if (probedVideo != streamSet.currentVideo || probedAudio != streamSet.currentAudio) {
            streamSet.copy(
                currentVideo = probedVideo ?: streamSet.currentVideo,
                currentAudio = probedAudio ?: streamSet.currentAudio,
            )
        } else streamSet
        activeVideoUrl = probedStreamSet.currentVideo.url

        // 探测 FFmpeg 管线是否可用（Android 走 MediaCodec 桥，桌面走软/硬解链）
        FfmpegCodecScheduler.probeAndSet(env.config.ffmpegPipelineEnabled)
        try {
            val started = sessionManager.start(
                probedStreamSet,
                offsetNanos,
                lastQuality,
            )
            if (!started) {
                if (switchToLibVlcFallback() && sessionManager.start(probedStreamSet, offsetNanos, lastQuality)) {
                    logger.warn("$debugLabel libvlc fallback started playback.")
                } else {
                    logger.error("$debugLabel Media session did not start.")
                    state.set(PlaybackState.ERROR)
                    host.mediaError = DreamMediaException.Network(
                        "Could not start media playback.",
                        isFatal = true,
                    )
                    return
                }
            }
        } catch (e: Exception) {
            // startStreams runs on the control executor (via safeExecute), which only guards
            // the submit() itself — an async failure here would otherwise be silently swallowed
            // by the executor and never reach the UI. Surface it so the display shows the error
            // (red) state instead of hanging on the loading placeholder forever.
            logger.error("$debugLabel Failed to start media session: ${e.message}")
            if (switchToLibVlcFallback() && runCatching { sessionManager.start(probedStreamSet, offsetNanos, lastQuality) }.getOrDefault(false)) {
                logger.warn("$debugLabel libvlc fallback started playback after exception.")
            } else {
                state.set(PlaybackState.ERROR)
                host.mediaError = e as? DreamMediaException
                    ?: DreamMediaException.Decode(e.message ?: "failed to start media session", isFatal = true)
                return
            }
        }
        if (sessionManager.isPlaying) {
            state.set(PlaybackState.PLAYING)
            // Keep the retry budget across early-EOS restarts: a session that delivers one frame
            // and then dies must not reset the consecutive-failure cap on every retry.
            refreshWarmAudioTracks()
            // Settles the live quality path, which applies by restarting the whole session.
            qualitySwitching.set(false)
        }
    }

    /**
     * Starts cached replay video instantly (no network, no audio).
     */
    private fun startReplayBootstrapVideo(boot: ReplayBootstrap) {
        if (terminated.get()) return
        val resume = (boot.positionNanos - REPLAY_LEAD_NS).coerceAtLeast(0L)
        if (sessionManager.startReplayVideoOnly(boot.snapshot, resume, boot.positionNanos, boot.audioPcm)) {
            replayVideoActive.set(true)
            state.set(PlaybackState.PLAYING)
            logger.debug("$debugLabel Replay bootstrap shown instantly, resuming at ${"%.1f".format(resume / 1_000_000.0)}ms.")
        }
        // On failure the bootstrap is left in place (replayVideoActive stays false): startStreams then
        // cold-starts at the saved position instead of attaching live to a replay that never started.
    }

    /**
     * Attaches live stream while replay video plays (false if attachment fails).
     */
    private fun attachLiveToReplay(streamSet: ActiveStreams, liveOffsetNanos: Long): Boolean {
        env.renderExecutor.execute { host.beginQualityHandoff() }
        if (!sessionManager.attachLiveAfterReplay(streamSet, liveOffsetNanos, lastQuality)) {
            env.renderExecutor.execute { host.cancelQualityHandoff() }
            return false
        }
        state.set(PlaybackState.PLAYING)
        logger.debug("$debugLabel Attached live after replay at ${"%.1f".format(liveOffsetNanos / 1_000_000.0)}ms.")
        return true
    }

    /**
     * Warms new-quality video as parallel channel (seamless switch).
     */
    private fun beginQualitySwitch(
        streamSet: ActiveStreams,
        offsetNanos: Long,
    ) {
        if (terminated.get()) return
        sessionManager.beginQualitySwitch(streamSet, offsetNanos, lastQuality)
    }

    /**
     * Stops the session.
     */
    private fun stopSession() {
        sessionManager.stop()
    }

    /**
     * Handles stream end: retry, loop VOD, or mark error.
     */
    private fun handleStreamEnd(stderr: String, normalEos: Boolean) {
        if (terminated.get()) return
        val position = clock.currentTime()
        val decision = retryPolicy.evaluate(stderr, normalEos, liveStream)
        if (decision != null) {
            // A mid-play transport failure (e.g. "Connection reset" from a throttling CDN edge)
            // takes the same recovery path as an early EOS: rotate off the host that truncated
            // the stream and resume where it died instead of replaying from the top.
            val midPlay = !liveStream && position * 10L < durationHintNanos * 9L &&
                durationHintNanos > EARLY_EOS_MIN_DURATION_NS && position > 0L
            if (midPlay) {
                // HW-decode fallback is NOT a CDN problem: never penalize/rotate the host, the
                // same URL is fine — only the decoder backend changed.
                val hwFallback = "[hw-decode fallback" in stderr
                if (!hwFallback) {
                    logger.warn(
                        "$debugLabel Mid-play failure at {}ms of {}ms ({}); rotating CDN host.",
                        position / 1_000_000L, durationHintNanos / 1_000_000L,
                        MediaUtil.truncate(stderr, 120),
                    )
                    CdnSpeedProbe.penalizeHost(activeVideoUrl)
                } else {
                    logger.warn(
                        "$debugLabel Mid-play hw-decode failure at {}ms of {}ms ({}); keeping host.",
                        position / 1_000_000L, durationHintNanos / 1_000_000L,
                        MediaUtil.truncate(stderr, 120),
                    )
                }
                primedStartPositionNanos.set(position)
            }
            scheduleRetry(decision.invalidateCache)
            return
        }

        if (normalEos && !liveStream) {
            // A CDN/DASH leg can report END_REACHED after only a few seconds. Treating that as a
            // completed VOD makes loop-enabled displays replay the same opening forever, which looks
            // like a player storm. Re-resolve the stream instead when EOS is clearly far from the end.
            // The classifier also covers the duration-unresolved case: a session dying while the
            // resolver has not reported yet must retry, not end the video (the 0.5 s auto-pause).
            val duration = durationHintNanos
            val earlyEnd = isEarlyEos(position, duration)
            if (earlyEnd) {
                logger.warn(
                    "$debugLabel Early EOS at {}ms of {}ms; re-resolving instead of looping.",
                    position / 1_000_000L, duration / 1_000_000L,
                )
                if (retryPolicy.exhausted) {
                    logger.error(
                        "$debugLabel Early EOS retries exhausted after {} attempts; stopping.",
                        retryPolicy.retries,
                    )
                    state.set(PlaybackState.ERROR)
                    host.mediaError = DreamMediaException.Decode(
                        "Stream ended prematurely at ${position / 1_000_000L}ms of ${duration / 1_000_000L}ms " +
                            "(all CDN mirrors exhausted)",
                        isFatal = true,
                    )
                    clock.reset(clock.currentTime())
                    return
                }
                // The CDN host that just truncated the stream is excluded from the next ranking, so
                // the re-resolve rotates to a different mirror instead of re-selecting the same
                // broken edge (whose burst-probe score stays cached and would win every time).
                CdnSpeedProbe.penalizeHost(activeVideoUrl)
                // Resume from the stall point instead of replaying from 0: the retry re-resolves
                // into a fresh session, but the viewer keeps watching where playback stopped.
                primedStartPositionNanos.set(position)
                scheduleRetry(invalidateCache = true)
                return
            }
            // A genuine full-length completion resets the retry budget: whatever failures happened
            // before were blips, and the next playback gets a fresh set of early-EOS attempts.
            retryPolicy.reset()
            if (host.shouldLoopOnEnd) {
                restartFromBeginning()
            } else {
                // Final frame stays on screen: tear the session down (Android pauses instead of stopping) and
                // park in PAUSED so a later play resumes from the end rather than re-running the tail.
                endedAtEnd.set(true)
                safeExecute {
                    stopSession()
                    state.set(PlaybackState.PAUSED)
                }
                // Report the end OUTSIDE the control executor: the host bounces this to the game thread
                // (it persists settings and may close a fullscreen overlay), and running it on the
                // executor blocked every later start/stop queued behind it — the reported "switching
                // video does nothing and the picture stays frozen".
                host.onPlaybackEnded(durationHintNanos, playbackGeneration)
            }
            return
        }

        if (stderr.isNotEmpty()) {
            // Cap generously so the full libvlc detail (errmsg + state + recent log lines) survives;
            // 120 chars was cutting the informative tail off "Unrecoverable: libvlc error...".
            logger.error("$debugLabel Unrecoverable: ${MediaUtil.truncate(stderr, 600)}.")
        }
        state.set(PlaybackState.ERROR)
        host.mediaError = DreamMediaException.Decode("Unrecoverable stream failure", isFatal = true)
        // Stop the clock so the progress bar doesn't keep advancing through a frozen frame.
        clock.reset(clock.currentTime())
    }

    /**
     * Loops VOD playback after normal end.
     */
    private fun restartFromBeginning() {
        if (!restartPending.compareAndSet(false, true)) return
        safeExecute {
            try {
                val ss = streams
                if (ss != null && !terminated.get() && !host.isPaused) {
                    endedAtEnd.set(false)
                    // beginSeek() restarts the existing native players in place. Rebase the
                    // software clock before doing that, otherwise every completed loop keeps the
                    // first session's origin and the position grows past the VOD duration.
                    clock.reset(0L)
                    if (!sessionManager.beginSeek(ss, 0, lastQuality)) {
                        startStreams(ss, 0)
                    }
                    events.onSeek(0L)
                }
            } finally {
                restartPending.set(false)
            }
        }
    }

    /**
     * Schedules re-initialization after exponential back-off delay.
     */
    private fun scheduleRetry(invalidateCache: Boolean) {
        val delayMs = retryPolicy.nextDelay()
        logger.warn("$debugLabel ${if (invalidateCache) "Cache invalidated" else "Transient error"}. Retry ${retryPolicy.retries}/$MAX_FETCH_RETRIES in $delayMs ms.")
        if (invalidateCache) {
            env.cacheInvalidator.invalidate(youtubeUrl)
            forgetResolvedStreamUrls()
        }
        state.set(PlaybackState.RESTARTING)
        RETRY_SCHEDULER.schedule({ dispatchInitialize() }, delayMs, TimeUnit.MILLISECONDS)
    }

    /**
     * Invalidates SSRF guard memo of stream URL redirects (for re-resolve).
     */
    private fun forgetResolvedStreamUrls() {
        val ss = streams ?: return
        MediaHostGuard.invalidate(ss.currentVideo.url)
        MediaHostGuard.invalidate(ss.currentAudio.url)
    }

    /** Starts `FFmpeg` from the current seek offset. No-op if already playing or not ready. */
    private fun doPlay() {
        if (!isReady || terminated.get()) return
        pauseRequested.set(false)
        if (isPausedWarm()) {
            sessionManager.resume()
            state.set(PlaybackState.PLAYING)
            return
        }
        if (sessionManager.isPlaying) return
        val ss = streams ?: return
        if (liveStream) {
            logger.debug("$debugLabel Live resume from cold pause; re-resolving playlist URLs.")
            // A live playlist captured before the pause points at segments the server has already
            // rotated away, so re-initializing on the cached resolve just hands FFmpeg dead URLs: it
            // then spends its reconnect budget failing, trips the stall path, and only *then* does
            // the re-resolve this branch always claimed to do — turning a resume into a minute of
            // black screen. Drop the memo first so the very first attempt is a live one.
            env.cacheInvalidator.invalidate(youtubeUrl)
            forgetResolvedStreamUrls()
            endedAtEnd.set(false)
            primedStartPositionNanos.set(0L)
            state.set(PlaybackState.RESTARTING)
            dispatchInitialize(coalesce = true)
            return
        }
        // A paused clock can retain the last frame at the exact VOD tail. Starting a fresh
        // session from that frozen offset immediately reaches EOS, which looks like a few
        // seconds of playback followed by an endless replay loop. Treat a tail position as
        // completed playback and restart from the beginning instead.
        val requestedOffset = if (endedAtEnd.getAndSet(false)) 0L else clock.originNanos
        val offset = resumeOffsetFor(requestedOffset, durationHintNanos)
        if (offset != requestedOffset) {
            logger.info("$debugLabel Ignoring stale tail resume at {}ms of {}ms; restarting from 0ms.",
                requestedOffset / 1_000_000L, durationHintNanos / 1_000_000L)
            clock.reset(0L)
        }
        startStreams(ss, offset)
    }

    /**
     * Pauses playback (warm pause on VOD, cold pause on live).
     */
    private fun doPause() {
        pauseRequested.set(true)
        if (!sessionManager.isPlaying) return
        if (!liveStream) {
            if (sessionManager.suspend(allowExternalProcess = true, retainBuffered = true)) {
                state.set(PlaybackState.PAUSED)
                return
            }
        }
        val heard = sessionManager.currentPacingNanos()
        clock.reset(
            when {
                liveStream -> 0L
                heard >= 0L -> heard
                else -> clock.currentTime()
            }
        )
        state.set(PlaybackState.PAUSED)
        stopSession()
    }

    /**
     * Full teardown: clears the frame buffer, stops stats, stops the session, releases GPU
     * resources (PBOs), and nulls [streams].
     */
    private fun doStop() {
        sessionManager.clearFrame()
        stats.stop()
        stopSession()
        sessionManager.cleanup()
        streams = null
        subtitleFetchId.incrementAndGet()
        subtitlesEnabled.set(false)
        subtitleTrack = null
        subtitleSecondaryTrack = null
        subtitleCues = emptyList()
        subtitleSecondaryCues = emptyList()
    }

    /**
     * Moves the seek offset to [nanos]. While playing this is an in-place seek: the picture freezes on its last frame until
     * the decoder resumes past the new position.
     */
    private fun doSeek(nanos: Long, fire: Boolean) {
        if (!isReady || !seekable) return
        endedAtEnd.set(false)
        // Clamp to just before the end of the stream: a seek past the last keyframe often makes
        // av_seek_frame fail (or the first grab return EOF), which used to stall the player or
        // cause it to restart the stream from the beginning. Duration above 0 is a VOD hint.
        val target = if (durationHintNanos > 0) nanos.coerceAtMost(durationHintNanos - SEEK_END_GUARD_NANOS) else nanos
        // Park the clock at the target right away so the UI reads the seeked position, and so no
        // pipe can pace one more frame against a half-updated timeline while the seek is set up.
        clock.reset(target)
        val ss = streams ?: return
        if (sessionManager.isPlaying) {
            // In-place seek — for playing, warm-paused AND parked sessions: set_time works on
            // paused libvlc players and preserves pause semantics. Seeking a warm-paused session
            // used to freeze it (stopSession), which silently destroyed the session; the next
            // play() then fell into doPlay's cold start at the seek target, which the user saw
            // as "seeking creates a brand-new player". beginSeek's resume block only re-plays
            // STOPPED/ENDED players, so a parked session stays parked at the new position.
            if (!sessionManager.beginSeek(ss, target, lastQuality)) {
                logger.warn("$debugLabel Seek to ${target / 1_000_000} ms fell back to a full stream restart.")
                startStreams(ss, target)
            } else {
                // A warm-paused/parked session reads its position back from the park anchor
                // (UI progress + resume position); keep it in step with the seek.
                sessionManager.repositionParked(target)
            }
        } else {
            // A dead session must not silently wait for a later play() to cold-start. Prime any
            // restart already in flight, then restart immediately when the state is otherwise
            // ready; this makes a seek deterministic even after a decoder stall or early EOS.
            primedStartPositionNanos.set(target)
            if (state.get() != PlaybackState.RESTARTING && !terminated.get()) {
                logger.warn("$debugLabel Seek to ${target / 1_000_000} ms with a dead session; restarting at target.")
                startStreams(ss, target)
            }
        }
        // The target is parked above so an in-flight restart and the UI both retain the requested
        // position; a dead session is restarted explicitly rather than deferred to doPlay.
        // The event carries the TARGET, never the live position: libvlc applies set_time
        // asynchronously, so the live position here still reads the pre-seek spot — reporting
        // that upstream made every synced seek land back at where playback was before it.
        if (fire) events.onSeek(target)
    }

    /**
     * Picks the closest available stream to [desired] quality. Updates [streams] via copy
     * and restarts `FFmpeg` when playing, or repositions seek offset when paused.
     */
    private fun changeQuality(desired: VideoQuality, userInitiated: Boolean) {
        val ss = streams ?: return
        val target = desired.targetHeight ?: return
        if (target == lastQuality || target == lastRequestedQuality) {
            if (DEBUG) logger.debug(
                "$debugLabel Quality switch no-op target=$target last=$lastQuality requested=$lastRequestedQuality."
            )
            return
        }
        lastRequestedQuality = target
        if (liveStream) {
            logger.debug("$debugLabel Live quality switch to ${target}p; re-resolving and restarting.")
            // Cleared once the restarted session reaches [startStreams].
            if (userInitiated) beginQualityStatus()
            primedStartPositionNanos.set(0L)
            state.set(PlaybackState.RESTARTING)
            dispatchInitialize(coalesce = true)
            return
        }
        if (isPausedWarm()) freezePausedWarmSession()
        val newSs = MediaStreamSelector.switchQuality(ss, target) ?: return
        val previousQuality = lastQuality
        streams = newSs
        lastQuality = MediaStreamSelector.parseQuality(newSs.currentVideo)
        host.videoContentAspect = newSs.currentVideo.contentAspect()
        host.videoContentHeight = newSs.currentVideo.height ?: 0
        env.renderExecutor.execute {
            if (sessionManager.isPlaying && !sessionManager.isParked()) {
                // Parallel quality switch: stage the new-resolution texture, but the live video keeps
                // decoding and rendering. The new resolution warms up in a second channel; fitTexture
                // promotes both (channel + texture) on its first frame, so the picture never freezes.
                // A genuine handoff failure rolls the metadata above back (see handleQualitySwitchAborted).
                pendingQualityRollback = QualityRollback(ss, previousQuality, target)
                // Announced only here: a real handoff outlives the click by seconds, whereas the direct
                // swap below finishes inside this very block, so flagging it would only ever flicker.
                if (userInitiated) beginQualityStatus()
                host.beginQualityHandoff()
                safeExecute { beginQualitySwitch(newSs, getCurrentTime()) }
            } else {
                // Nothing decoding (so, just paused): no frames would arrive to drive a handoff, so swap
                // directly — there's no async attempt in flight to roll back if this fails later.
                pendingQualityRollback = null
                host.reloadTexture()
                safeExecute { clock.moveTo(getCurrentTime()) }
                // A direct swap is done the moment it returns: there is no handoff to wait out.
                qualitySwitching.set(false)
            }
        }
    }

    /**
     * Selects the rendition identified by [trackUrl]. Desktop replaces only the audio channel;
     * Android rebuilds the native session at the current position to avoid unsafe player reuse.
     */
    private fun changeAudioTrack(trackUrl: String) {
        val ss = streams ?: return
        if (trackUrl == ss.currentAudio.url) return
        val newSs = MediaStreamSelector.switchAudioTrack(ss, trackUrl) ?: return
        streams = newSs
        audioTrackSwitching.set(true)
        refreshWarmAudioTracks()
        try {
            val offset = getCurrentTime()
            if (!sessionManager.restartAudio(newSs, offset, lastQuality)) {
                // Keep the metadata and UI honest when the native audio channel could not
                // be restarted (for example, before the first player was created), and try to
                // restore the previous rendition after a partially applied native replacement.
                streams = ss
                sessionManager.restartAudio(ss, offset, lastQuality)
            }
        } finally {
            audioTrackSwitching.set(false)
        }
    }

    /**
     * Re-declares which dubs the session keeps pre-warmed: every selectable track except the playing
     * one. Live sources are excluded — they have no seekable spawn position a shadow could hold.
     */
    private fun refreshWarmAudioTracks() {
        val ss = streams
        if (ss == null || liveStream) {
            sessionManager.setWarmAudioTracks(emptyList())
            return
        }
        val playing = ss.currentAudio.url
        sessionManager.setWarmAudioTracks(
            getAvailableAudioTracks()
                .filter { it.url != playing }
                .map { WarmTrack(it.url, it.seekByDecoding) },
        )
    }

    /** Is warm session paused? */
    private fun isPausedWarm(): Boolean =
        state.get() == PlaybackState.PAUSED && sessionManager.isParked()

    /**
     * Converts a warm-paused session back to the ordinary paused representation before operations that
     * need a cold restart later (quality / backend switch). This preserves pause semantics instead of
     * accidentally starting decode while the UI still says paused. Seeks must NOT freeze a warm
     * session: they seek it in place (see [doSeek]) so pause -> seek -> resume stays seamless.
     */
    private fun freezePausedWarmSession() {
        val pos = sessionManager.parkedPositionNanos() ?: getCurrentTime()
        stopSession()
        clock.reset(pos)
        state.set(PlaybackState.PAUSED)
    }

    private fun MediaStream.contentAspect(): Double {
        val w = width ?: return 0.0
        val h = height ?: return 0.0
        return if (w > 0 && h > 0) w / h.toDouble() else 0.0
    }

    /**
     * Drains [initCallbacks] and invokes each callback when [run] is true. Marks the drain done
     * first, so a callback registered concurrently either lands in the list before it empties or
     * runs immediately in [whenInitialized] — never both, never neither.
     */
    private fun drainInitCallbacks(run: Boolean) {
        if (run) initDrained.set(true)
        // Remove one at a time by identity so a callback added mid-drain is never wiped without running
        while (true) {
            val cb = initCallbacks.firstOrNull() ?: break
            if (initCallbacks.remove(cb) && run) cb()
        }
    }

    /** Submits [action] to the control executor if the player is not terminated. */
    private fun safeExecute(action: () -> Unit) {
        if (!terminated.get() && !controlExecutor.isShutdown)
            runCatching { controlExecutor.submit(action) }
    }

    /** True when the player is in a state where playback operations are valid. */
    private val isReady: Boolean
        get() = state.get()
            .let { it == PlaybackState.PLAYING || it == PlaybackState.PAUSED || it == PlaybackState.RESTARTING }
}

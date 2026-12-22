package com.dreamdisplaysx.media.player.managers

import com.dreamdisplaysx.media.player.diagnostics.MediaDiagnostics
import com.dreamdisplaysx.media.player.util.LibVlcLogRotation
import com.dreamdisplaysx.util.log.DreamLog
import com.dreamdisplaysx.util.natives.AndroidPaths
import com.sun.jna.Callback
import com.sun.jna.CallbackThreadInitializer
import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.NativeLong
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * Low-level JNA binding to the libvlc shared library, mirroring VideoPlayer's [VlcLibrary].
 *
 * The natives are loaded by [LibVlcNativesLoader] (which sets `jna.library.path` and
 * `VLC_PLUGIN_PATH`); this object just calls `Native.load("libvlc", LibVlc::class.java)`.
 */
object LibVlc {

    private val logger = com.dreamdisplaysx.util.log.DreamLog.of("LibVlc")

    /**
     * JNA's default callback policy detaches a thread it attached after the first callback. VLC's
     * Android bridge caches that thread's JNIEnv in its own pthread TLS, so make callback threads stay
     * attached until their native owner exits. This is a mitigation for the JNA/VLC TLS ordering
     * hazard; Android loading order below is the stronger protection because it creates VLC's JNI TLS
     * key before JNA can create its callback TLS key.
     */
    private val androidCallbackThreadInitializer =
        CallbackThreadInitializer(true, false, "DreamDisplaysX-libvlc")

    /** Applies the Android callback-thread policy before libvlc can invoke [callback]. */
    fun configureCallbackThread(callback: Callback) {
        if (!com.dreamdisplaysx.util.OsInfo.isAndroid) return
        runCatching {
            Native.setCallbackThreadInitializer(callback, androidCallbackThreadInitializer)
        }.onFailure {
            logger.debug("Could not configure JNA callback thread policy: {}", it.message)
        }
    }

    // ── Event constants ──────────────────────────────────────────────────────

    const val LIBVLC_MEDIA_PLAYER_PLAYING = 0x104
    const val LIBVLC_MEDIA_PLAYER_PAUSED = 0x105
    const val LIBVLC_MEDIA_PLAYER_STOPPED = 0x106
    const val LIBVLC_MEDIA_PLAYER_END_REACHED = 0x109
    const val LIBVLC_MEDIA_PLAYER_ENCOUNTERED_ERROR = 0x10A
    const val LIBVLC_MEDIA_PLAYER_TIME_CHANGED = 0x10B
    const val LIBVLC_MEDIA_PLAYER_LENGTH_CHANGED = 0x111
    /**
     * libvlc_state_t values returned by libvlc_media_player_get_state — these are tiny integers
     * (Playing=3, Paused=4, Stopped=5, Ended=6), NOT the libvlc_event_e constants above (0x1xx).
     * Never compare a state against the event constants.
     */
    const val LIBVLC_STATE_PLAYING = 3
    const val LIBVLC_STATE_PAUSED = 4
    const val LIBVLC_STATE_STOPPED = 5
    const val LIBVLC_STATE_ENDED = 6
    const val LIBVLC_ENDED = 6 // legacy alias for LIBVLC_STATE_ENDED

    // libvlc_media_slave_type_t (libvlc_media.h)
    const val LIBVLC_MEDIA_SLAVE_TYPE_AUDIO = 1

    private val RV32 = byteArrayOf('R'.code.toByte(), 'V'.code.toByte(), '3'.code.toByte(), '2'.code.toByte())

    // ── Singleton libvlc instance ────────────────────────────────────────────

    @Volatile
    private var instance: Pointer? = null

    @Volatile
    private var loadError: Throwable? = null

    /**
     * `-Ddreamdisplaysx.verboseLibvlc=true` switches libvlc to `--verbose=2` AND mirrors every
     * libvlc log line (all severities) to `dreamdisplaysx/logs/libvlc.log` for offline diagnosis
     * of stalls/freezes, decoder selection and stream errors. Off by default (noise).
     */
    private val verboseLibvlc: Boolean by lazy {
        System.getProperty("dreamdisplaysx.verboseLibvlc", "false").equals("true", ignoreCase = true)
    }

    /** Where the verbose libvlc log is mirrored. */
    private val verboseLibvlcLogFile: File by lazy {
        System.getProperty("dreamdisplaysx.libvlcLogFile")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: run {
                // Requirement: keep the libvlc log beside Minecraft's own `latest.log`. `DreamLog`
                // is configured with `<gameDir>/logs` during client init, which is the same folder
                // the launcher's log viewer reads; `AndroidPaths.logsDirectory()` is the fallback
                // for the paths that never call [DreamLog.configure] (dedicated servers, probes).
                val directory = DreamLog.logDirectory() ?: AndroidPaths.logsDirectory()
                File(directory ?: File("./logs"), "libvlc.log")
            }
    }

    /** Lazily opened writer for the current run; the previous run is compressed before opening it. */
    private val verboseLogWriter: PrintWriter? by lazy {
        if (!verboseLibvlc) null
        else runCatching {
            verboseLibvlcLogFile.parentFile?.mkdirs()
            LibVlcLogRotation.rotate(verboseLibvlcLogFile)?.let { rotated ->
                logger.info("Rotated previous libvlc log to {}", rotated.absolutePath)
            }
            // Every startup gets a fresh UTF-8 file. Each line is flushed so a hard freeze right
            // after a message never loses the final diagnosis lines.
            PrintWriter(
                OutputStreamWriter(
                    FileOutputStream(verboseLibvlcLogFile, false),
                    StandardCharsets.UTF_8,
                ),
                true,
            )
        }.getOrElse {
            logger.warn("Verbose libvlc log file unavailable ({}): {}", verboseLibvlcLogFile.absolutePath, it.message)
            null
        }
    }

    @Volatile
    private var loadAttempted = false

    /** Set once before first [ensureLoaded]; enables `--avcodec-hw=any` when true. */
    @Volatile
    var useHwAccel: Boolean = true

    // ── Hardware-decode backend chain & auto-fallback ────────────────────────

    /** GPU vendor used to pick the preferred hw-decode backend on Windows. */
    private enum class GpuVendor { NVIDIA, INTEL, AMD, UNKNOWN }

    /**
     * Ordered hw-decode backend candidates for this machine, ending with software decode
     * (`"none"`, an explicit `:avcodec-hw=none` so libvlc cannot silently pick a broken
     * backend). Playback failure walks the chain: each [advanceHwBackendAfterHwFailure]
     * moves to the next candidate and the session restarts with the new media-level
     * `:avcodec-hw` option. Never reordered at runtime: the GPU does not change.
     *
     * The first candidate per vendor follows the FFmpeg `-hwaccel` best-practice table:
     *   Windows NVIDIA → cuda (NVDEC), Intel → qsv, AMD → d3d11va
     *   Linux  NVIDIA → cuda, Intel/AMD → vaapi (Mesa)
     *   macOS  all    → videotoolbox (only system-level HW API)
     * A generic d3d11va (Windows) / vaapi (Linux) fallback step sits before software decode,
     * which is always the last resort — never crash, never deadlock.
     */
    private val hwBackendChain: List<String> by lazy {
        when {
            com.dreamdisplaysx.util.OsInfo.isAndroid -> emptyList()
            com.dreamdisplaysx.util.OsInfo.isWindows -> when (detectGpuVendor()) {
                GpuVendor.NVIDIA -> listOf("cuda", "d3d11va", "none")
                GpuVendor.INTEL -> listOf("qsv", "d3d11va", "none")
                GpuVendor.AMD -> listOf("d3d11va", "none")
                GpuVendor.UNKNOWN -> listOf("d3d11va", "none")
            }
            com.dreamdisplaysx.util.OsInfo.isLinux -> when (detectGpuVendor()) {
                GpuVendor.NVIDIA -> listOf("cuda", "vaapi", "none")
                GpuVendor.INTEL, GpuVendor.AMD, GpuVendor.UNKNOWN -> listOf("vaapi", "none")
            }
            com.dreamdisplaysx.util.OsInfo.isMac -> listOf("videotoolbox", "none")
            else -> listOf("any", "none")
        }
    }

    /** Index into [hwBackendChain] for the NEXT session start; bumped on hw-decode failure. */
    @Volatile
    private var hwBackendStep: Int = 0

    /**
     * libvlc log markers that identify a hardware-decode backend failure (as opposed to a
     * network/stream error). Mirrors the exact strings libvlc 3.0's avcodec/d3d11va modules
     * log: surface-allocation failure and the timestamp-conversion failures that precede it
     * (observed on NVIDIA d3d11va: "Timestamp conversion failed for X: no reference clock"
     * then "Could not convert timestamp 0 for FFmpeg", finally "hardware acceleration
     * picture allocation failed").
     */
    private val HW_FAILURE_MARKERS = arrayOf(
        "hardware acceleration picture allocation failed",
        "Timestamp conversion failed",
        "Could not convert timestamp",
        "Failed to create Direct3D device",
        "DXVA2 decoding is not supported",
    )

    /**
     * Detects the GPU vendor:
     *   Windows — probes the driver DLLs present in System32; `nvcuda.dll`/`nvapi64.dll` mark
     *     NVIDIA (and `nvcuda.dll` is exactly what the `cuda` backend needs), `ig9icd64.dll` /
     *     legacy `igfxcmrt64.dll` mark Intel, `aticfx64.dll`/`amdvlk64.dll` mark AMD.
     *   Linux — reads `/sys/class/drm/cardN/device/vendor` (PCI vendor id) which needs no
     *     subprocess: 0x10de NVIDIA, 0x8086 Intel, 0x1002 AMD. Falls back to [GpuVendor.UNKNOWN]
     *     when the files are unreadable (e.g. a container without sysfs GPU visibility).
     *   macOS — always [GpuVendor.UNKNOWN]: VideoToolbox is vendor-independent.
     */
    private fun detectGpuVendor(): GpuVendor {
        if (com.dreamdisplaysx.util.OsInfo.isWindows) {
            val sys32 = File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32")
            fun has(vararg names: String) = names.any { File(sys32, it).exists() }
            return when {
                has("nvcuda.dll", "nvapi64.dll") -> GpuVendor.NVIDIA
                has("ig9icd64.dll", "igfxcmrt64.dll", "igfxDI.dll") -> GpuVendor.INTEL
                has("aticfx64.dll", "amdvlk64.dll") -> GpuVendor.AMD
                else -> GpuVendor.UNKNOWN
            }
        }
        if (com.dreamdisplaysx.util.OsInfo.isLinux) {
            // /sys/class/drm/cardN/device/vendor holds "0x10de" etc. for each GPU.
            val drm = java.io.File("/sys/class/drm")
            val vendors = drm.listFiles { f ->
                f.isDirectory && f.name.startsWith("card")
            }.orEmpty().mapNotNull { card ->
                val f = java.io.File(card, "device/vendor")
                if (f.exists()) runCatching { f.readText().trim() }.getOrNull() else null
            }.distinct()
            return when {
                vendors.any { it.equals("0x10de", true) } -> GpuVendor.NVIDIA
                vendors.any { it.equals("0x8086", true) } -> GpuVendor.INTEL
                vendors.any { it.equals("0x1002", true) } -> GpuVendor.AMD
                else -> GpuVendor.UNKNOWN
            }
        }
        return GpuVendor.UNKNOWN
    }

    /**
     * Advances [hwBackendChain] to the next candidate when [recentLog] contains a
     * hardware-decode failure marker. Returns the new backend (`"none"` = software decode)
     * so the caller can report it, or null when nothing changed (no hw failure detected, an
     * explicit `-Ddreamdisplaysx.hwDecode` override is set, or already at the last candidate).
     * The instance-level `--avcodec-hw` was fixed when the libvlc instance was created, but
     * the media-level `:avcodec-hw` built by [configuredHwBackend] on the next start wins.
     */
    fun advanceHwBackendAfterHwFailure(recentLog: List<String>): String? {
        if (!useHwAccel || MediaDiagnostics.noHardwareAccel) return null
        if (System.getProperty("dreamdisplaysx.hwDecode") != null) return null
        if (hwBackendChain.isEmpty()) return null
        if (recentLog.none { line -> HW_FAILURE_MARKERS.any { it in line } }) return null
        val next = hwBackendStep + 1
        if (next >= hwBackendChain.size) return null
        hwBackendStep = next
        logger.warn(
            "Hardware-decode backend failure detected; switching to '{}' for the next attempt.",
            hwBackendChain[next],
        )
        return hwBackendChain[next]
    }

    val lib: LibVlcNative by lazy {
        // NOTE: do NOT call ensureLoaded() here — ensureLoaded() itself resolves `lib` while
        // creating the instance, which would deadlock on the lazy initializer. The caller is
        // expected to call ensureLoaded() (via the session manager) before touching `lib`.
        Native.load(libVlcLoadTarget(), LibVlcNative::class.java)
    }

    /**
     * Returns the JNA load target for libvlc: the absolute .so path on Android (JNA's generic
     * Linux name mapping would otherwise turn "libvlc" into a doubled "liblibvlc.so"), or the
     * plain "libvlc" library name on desktop.
     */
    private fun libVlcLoadTarget(): String =
        com.dreamdisplaysx.media.player.util.LibVlcNativesLoader.jnaLoadTarget() ?: "libvlc"

    /** Returns the singleton libvlc instance pointer. */
    val libvlcInstance: Pointer get() = instance ?: throw IllegalStateException("LibVLC not loaded")

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (instance != null) return true
        if (loadAttempted && loadError != null) return false
        loadAttempted = true
        try {
            // NativesDownloader.ensure() is called by LibVlcNativesLoader.load() which sets up
            // jna.library.path and the VLC_PLUGIN_PATH system property. The low-level binding must
            // pass the plugin path explicitly to libvlc_new (vlcj does this internally; libvlc does
            // NOT read the Java system property).
            com.dreamdisplaysx.media.player.util.LibVlcNativesLoader.load()
            // Android must run libvlc.so's JNI_OnLoad through System.load BEFORE JNA creates its
            // callback TLS key. VLC stores JNIEnv* in its own pthread key; creating that key first
            // makes AOSP's key-destructor order detach the JVM from under VLC at natural EOF. JNA
            // then resolves the already-loaded handle below. If System.load is unavailable on an
            // unusual launcher, retain the older explicit bridge as a best-effort fallback.
            val androidJniLoaded =
                com.dreamdisplaysx.util.OsInfo.isAndroid &&
                    com.dreamdisplaysx.media.player.util.LibVlcNativesLoader.loadAndroidLibraryBeforeJna()
            Native.load(libVlcLoadTarget(), LibVlcNative::class.java)
            if (com.dreamdisplaysx.util.OsInfo.isAndroid && !androidJniLoaded) {
                com.dreamdisplaysx.media.player.util.LibVlcNativesLoader.injectAndroidJniOnLoad()
            }
            val opts = mutableListOf("--no-video-title-show", "--no-snapshot-preview", "--verbose=1",
                "--no-keyboard-events", "--no-mouse-events",
                "--network-caching=${networkCachingMs()}",
                "--file-caching=${networkCachingMs()}", "--live-caching=600", "--audio-filter=scaletempo")
            // Instance-level browser UA so EVERY http request (including the :input-slave audio
            // stream, which is a separate HTTP transaction from the video) carries a browser-shaped
            // User-Agent. Bilibili/YouTube CDNs reject libvlc's default UA, and media-level options
            // only apply to the primary video URL — the merged audio slave would still be 401/403'd.
            opts.add("--http-user-agent=${com.dreamdisplaysx.media.player.util.LibVlcMediaOptions.BROWSER_USER_AGENT}")
            // Hardware-accelerated decoding. libvlc 3.0's vmem callbacks work together with
            // --avcodec-hw: the avcodec module decodes on the GPU then copies the frame back to
            // system memory before handing it to the lock callback (copy-back) — the same D3D11VA /
            // DXVA2 copy-back that raw FFmpeg supports, since libvlc's avcodec module IS FFmpeg.
            // We pick the backend explicitly per-vendor/OS instead of `any`: `any` can pick a
            // surface backend that libvlc 3.0 fails to copy back from (then it silently falls
            // back to software and the F3 debug overlay reports "software").
            //   Windows NVIDIA → cuda (NVDEC, most reliable on NVIDIA); Intel → qsv; AMD → d3d11va.
            //   Linux NVIDIA → cuda; Intel/AMD → vaapi (Mesa); Mac → videotoolbox.
            // The media-level `:avcodec-hw` (configuredHwBackend, below) walks the same chain and
            // steps down on hw-decode failure (cuda → d3d11va → software, etc.) — the instance
            // option here only seeds the very first session.
            // Override with -Ddreamdisplaysx.hwDecode=<backend> (e.g. dxva2, any, or "" to disable).
            // Android: the single monolithic libvlc.so has EVERY plugin statically linked
            // (VLC-Android builds it with loadplugins disabled — the `--plugin-path` option is
            // compiled out entirely, so passing it makes libvlc_new return null), so no plugin
            // path is needed or accepted here. The OpenSL ES audio output must be forced
            // (`--aout=opensles` — note the module's real name; `opensl` does not exist and the
            // aout bank would fall back to PulseAudio/ALSA probes that abort on Android).
            // Android vmem playback uses explicit software avcodec by default. The Pojav/FCL JVM
            // does not expose android.media.MediaCodecList, so probing MediaCodec only emits a JNI
            // failure before falling back to avcodec and can leave extra native decoder state behind.
            // A non-empty -Ddreamdisplaysx.hwDecode override remains available for a launcher that
            // supplies a working MediaCodec bridge. MobileGlues also gets a smaller avcodec thread
            // pool because its GL translation buffers share the same native memory budget.
            if (com.dreamdisplaysx.util.OsInfo.isAndroid) {
                opts.add("--aout=opensles")
                opts.add("--codec=${androidDecoderModule()}")
                val decoderThreads = com.dreamdisplaysx.media.player.util.AndroidRendererCompat.avcodecThreads()
                opts.add("--avcodec-threads=$decoderThreads")
                if (com.dreamdisplaysx.media.player.util.AndroidRendererCompat.isMobileGlues()) {
                    logger.info(
                        "OpenGL-on-GLES translation layer detected; using software avcodec with {} decoder thread(s).",
                        decoderThreads,
                    )
                }
                // No proxy option is passed: this libvlc-all AAR compiled `--http-proxy` out
                // entirely (it warns "option --http-proxy no longer exists"), and VLC-Android's
                // http access module unconditionally calls vlc_getProxyUrl() regardless, so the
                // option can neither skip nor redirect the JNI system-proxy probe. Instead the
                // probe itself is made safe: libvlc's JNI_OnLoad only completes (caching the
                // java/lang/System.getProperty jclass/jmethodID) when the android.os.Environment
                // stub shipped in this mod is visible to FindClass — see
                // LibVlcNativesLoader.ensureAndroidEnvironmentStubVisible(). With the bridge fully
                // initialised, vlc_getProxyUrl reads http.proxyHost via JNI, gets null (unset on
                // a game JVM) and treats it as "no proxy" → direct connection, no crash.
            } else {
                // Seed the FIRST session's hw backend from the chain head (the instance option is
                // fixed for the process lifetime; runtime fallback is driven per-media by
                // currentHwBackend() in LibVlcSessionManager.start, which overrides this).
                val backend = configuredHwBackend()
                if (backend != null) opts.add("--avcodec-hw=$backend")
            }
            // libvlc drops frames that arrive late against the master clock. The default is ON, and
            // when the clock is system-clock (`:no-audio`), the vout may still drop ~35% of frames
            // (observed: 1080P 30fps source → Frame int 39/58/230ms — min=39ms ≈ 25fps cadence,
            // avg=58ms ≈ 17fps). Disabling dropping (`--no-drop-late-frames`) and skipping
            // (`--no-skip-frames`) lets the vout display every frame. The risk is A/V desync if the
            // decoder genuinely falls behind. Enable with `-Ddreamdisplaysx.noDropLateFrames=true`.
            if (System.getProperty("dreamdisplaysx.noDropLateFrames", "false").equals("true", ignoreCase = true)) {
                opts.add("--no-drop-late-frames")
                opts.add("--no-skip-frames")
            }
            // Verbose libvlc logging (diagnostic): lets us see which decoder/backend libvlc actually
            // selects and why it might fall back to software. Off by default (noise). The default
            // `--verbose=1` (errors + warnings) stays on so the log sink below can capture real
            // failure reasons; `--verbose=2` additionally shows info/debug, mirrored to the
            // verbose log file (see [verboseLogWriter]).
            if (verboseLibvlc) {
                opts.remove("--verbose=1")
                opts.add("--verbose=2")
            }
            instance = libcCreateInstance(opts)
            installLogSink()
            loadError = null
            return true
        } catch (t: Throwable) {
            loadError = t
            logger.warn("LibVLC low-level load failed: ${t.message}")
            return false
        }
    }

    // ── Error helpers ────────────────────────────────────────────────────────

    fun errmsg(): String = try {
        val msg = lib.libvlc_errmsg()
        if (msg == null) "" else msg.getString(0)
    } catch (_: RuntimeException) { "" }

    /**
     * Most recent libvlc log lines, most-recent last. Wired via [libvlc_log_set] so a bare
     * `libvlc error:` (errmsg is thread-local and usually empty on the event thread) can be
     * enriched with the real reason libvlc logged. Bounded to avoid unbounded growth.
     */
    private val logRing = java.util.Collections.synchronizedList(mutableListOf<String>())
    private const val LOG_RING_CAP = 40

    /** Installs the libvlc log sink once the instance exists; safe to call repeatedly. */
    private fun installLogSink() {
        val inst = instance ?: return
        try {
            // The field reference below keeps the JNA trampoline strongly reachable for GC.
            configureCallbackThread(logCallback)
            lib.libvlc_log_set(inst, logCallback, null)
            logSinkInstalled = true
        } catch (t: Throwable) {
            logger.warn("libvlc log callback unavailable: ${t.message}")
        }
    }

    /** Strongly referenced libvlc log callback: forwards recent messages into [logRing]. */
    private val logCallback: LogCallback = LogCallback { _, level, _, fmt, args ->
        try {
            val text = formatLogLine(fmt, args) ?: return@LogCallback
            val line = if (level >= 3) "E: $text" else "W: $text"
            synchronized(logRing) {
                logRing.add(line)
                while (logRing.size > LOG_RING_CAP) logRing.removeAt(0)
            }
            verboseLogWriter?.let { w ->
                synchronized(w) {
                    w.println("[$level] $text")
                }
            }
        } catch (_: Throwable) { /* never throw from a native callback */ }
    }

    @Volatile
    private var logSinkInstalled = false

    /**
     * Formats a libvlc (fmt, va_list) pair via the C runtime's vsnprintf. Falls back to the raw
     * format string when vsnprintf is unavailable (e.g. Android where the CRT is private).
     */
    private fun formatLogLine(fmt: Pointer?, args: Pointer?): String? {
        if (fmt == null) return null
        val fn = vsnprintfFn ?: return runCatching { fmt.getString(0) }.getOrNull()
        return try {
            val buf = Memory(1024)
            val n = fn.invokeInt(arrayOf(buf, 1024L, fmt, args))
            if (n < 0) null else buf.getString(0, "UTF-8").trim().ifEmpty { null }
        } catch (_: Throwable) { null }
    }

    /** Lazily bound C-runtime vsnprintf (ucrtbase/msvcrt/libc), used to expand libvlc's va_list log args. */
    private val vsnprintfFn: Function? by lazy {
        // Candidate (library, symbol) pairs so we survive Windows UCRT-vs-msvcrt and libc naming.
        val candidates = if (com.sun.jna.Platform.isWindows()) {
            arrayOf("ucrtbase" to "vsnprintf", "msvcrt" to "vsnprintf", "msvcrt" to "_vsnprintf")
        } else {
            arrayOf("c" to "vsnprintf", "libc" to "vsnprintf")
        }
        candidates.firstNotNullOfOrNull { (libName, symbol) ->
            runCatching { NativeLibrary.getInstance(libName).getFunction(symbol) }.getOrNull()
        }
    }

    /** Returns the most recent libvlc error/warning log lines (most recent last), capped. */
    fun recentLogLines(limit: Int = 8): List<String> = synchronized(logRing) {
        logRing.takeLast(limit.coerceAtMost(LOG_RING_CAP))
    }

    /** Sentinel picture token returned by a lock callback when the frame must be dropped. */
    fun dropToken(): Pointer = Pointer.createConstant(0x7FFFFFFFL)

    // ── Media / instance helpers ─────────────────────────────────────────────

    /** Creates a libvlc instance with the given options. */
    private fun libcCreateInstance(options: List<String>): Pointer {
        NativeStringArray(options).use { arr ->
            val ptr = lib.libvlc_new(options.size, arr.pointer())
            if (ptr == null) throw IllegalStateException("libvlc_new returned null: ${errmsg()}")
            return ptr
        }
    }

    /** Creates a libvlc media object from a URL with media-level options. */
    fun createMedia(url: String, options: Array<String>): Pointer {
        val media = lib.libvlc_media_new_location(libvlcInstance, url)
        if (media == null) throw IllegalStateException("libvlc_media_new_location returned null: ${errmsg()}")
        for (opt in options) {
            lib.libvlc_media_add_option(media, opt)
        }
        return media
    }

    /** Helper: create a direct ByteBuffer of a given size and return its Pointer. */
    fun allocateBuffer(size: Int): java.nio.ByteBuffer =
        java.nio.ByteBuffer.allocateDirect(size).order(java.nio.ByteOrder.nativeOrder())

    // ── NativeStringArray ────────────────────────────────────────────────────

    class NativeStringArray(private val values: List<String>) : AutoCloseable {
        private val strings = ArrayList<Memory>(values.size)
        private val pointer = Memory((values.size + 1L) * Native.POINTER_SIZE)

        init {
            for (i in values.indices) {
                val mem = utf8(values[i])
                strings.add(mem)
                pointer.setPointer(i.toLong() * Native.POINTER_SIZE, mem)
            }
            pointer.setPointer(values.size.toLong() * Native.POINTER_SIZE, null)
        }

        fun pointer(): Pointer = pointer
        override fun close() { strings.clear() }
    }

    private fun utf8(s: String): Memory {
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        val mem = Memory((bytes.size + 1).toLong())
        mem.write(0, bytes, 0, bytes.size)
        mem.setByte(bytes.size.toLong(), 0)
        return mem
    }

    // ── Media decoder info (F3 diagnostics) ─────────────────────────────────

    /**
     * The Android decoder module for `--codec`. Pojav/FCL's desktop JVM cannot load Android's
     * MediaCodec classes, so the default is explicit software avcodec. A non-empty
     * `dreamdisplaysx.hwDecode` override can opt into a launcher-provided MediaCodec bridge.
     */
    private fun androidDecoderModule(): String =
        com.dreamdisplaysx.media.player.util.AndroidDecoderPolicy.module(
            useHwAccel = useHwAccel,
            noHardwareAccel = MediaDiagnostics.noHardwareAccel,
            override = System.getProperty("dreamdisplaysx.hwDecode"),
        )

    /**
     * The hw-decode backend for the NEXT session start. Null only when hw decode is globally
     * disabled (`useHwAccel=false` / `-Ddreamdisplaysx.noHardwareAccel`) — the caller then adds
     * no `avcodec-hw` option at all. Otherwise returns the backend name, INCLUDING `"none"` for
     * explicit software decode (an empty `-Ddreamdisplaysx.hwDecode=` override, or the chain's
     * last step after repeated hw failures). Returning `"none"` matters: with no option libvlc
     * defaults to `any` and may silently re-pick the very hw backend that just failed.
     */
    fun currentHwBackend(): String? {
        // Android selects a decoder module with --codec; --avcodec-hw is a desktop-only option.
        if (com.dreamdisplaysx.util.OsInfo.isAndroid) return null
        if (!useHwAccel || MediaDiagnostics.noHardwareAccel) return null
        val override = System.getProperty("dreamdisplaysx.hwDecode")
        if (override != null) {
            // Empty override → explicit software decode ("none"); non-blank forces that backend.
            return override.takeIf { it.isNotBlank() } ?: "none"
        }
        return hwBackendChain.getOrNull(hwBackendStep)
    }

    /** Backend name for display (F3 / logs); null when hw decode is disabled or at "none". */
    fun configuredHwBackend(): String? = currentHwBackend()?.takeIf { it != "none" }

    /**
     * Network and file caching in milliseconds, configurable via `-Ddreamdisplaysx.networkCachingMs`.
     * Default is 300ms (libvlc's default). Larger values (e.g. 2000-5000) pre-buffer more data,
     * which can smooth out slow CDN delivery — relevant if 1080P video FPS is pinned at ~16-20 fps
     * while 4K reaches 25-38 (same decoder, same clock, different CDN / DASH fragment pacing).
     * Applied to both `--network-caching` and `--file-caching` at instance level.
     */
    fun networkCachingMs(): Int {
        val v = System.getProperty("dreamdisplaysx.networkCachingMs")?.trim()
        return v?.toIntOrNull()?.coerceIn(100, 30000) ?: 300
    }

    /**
     * Reads the active video decoder's human-readable name via
     * `libvlc_media_player_get_video_decoder_info`. libvlc allocates a
     * `libvlc_media_decoder_info_t {char *psz_name; char *psz_description; int i_type;}` and we must
     * release it with `libvlc_media_decoder_info_release`. The API takes a pointer-to-pointer, so the
     * JNA binding uses [PointerByReference] (a struct-by-value binding would read garbage and never
     * report a name).
     *
     * When the API is unavailable on this libvlc build (returns non-zero / null) we fall back to
     * [configuredHwBackend] so the F3 overlay reports the intended backend ("dxva2") instead of
     * staying at the default "software" even though decoding IS on the GPU.
     */
    fun videoDecoderName(player: Pointer): String? {
        // The libvlc-all AAR's monolithic libvlc.so (VLC-Android 3.7.5) does NOT export
        // libvlc_media_player_get_video_decoder_info / libvlc_media_decoder_info_release
        // (verified against its .dynsym: the symbols are absent). Calling them through JNA
        // throws UnsatisfiedLinkError on every F3 refresh (observed twice in hs_err_pid19065.log,
        // threads 0x76d4f93260 / 0x76d5680aa0). Report the configured MediaCodec chain instead.
        if (com.dreamdisplaysx.util.OsInfo.isAndroid) {
            return androidDecoderModule()
        }
        return try {
            val dec = PointerByReference()
            val enc = PointerByReference()
            if (lib.libvlc_media_player_get_video_decoder_info(player, dec, enc) != 0) {
                logger.debug("get_video_decoder_info returned non-zero for player; falling back to configured backend.")
                return configuredHwBackend()
            }
            val d = dec.value ?: return configuredHwBackend()
            // libvlc_media_decoder_info_t { char *psz_name; char *psz_description; int i_type; }
            // psz_name is usually just the module ("avcodec"); psz_description carries the concrete
            // backend (e.g. "H.264/AVC (DXVA2.0 by AMD)" or "FFmpeg..."). Prefer the description and
            // fall back to the name so the F3 overlay shows the real decoder (DXVA2/d3d11va/vaapi)
            // instead of always reading back "software".
            val name = runCatching { d.getPointer(0)?.getString(0, "UTF-8")?.takeIf { it.isNotBlank() } }
                .getOrNull()
            val description = runCatching { d.getPointer(Native.POINTER_SIZE.toLong())?.getString(0, "UTF-8") }
                .getOrNull()?.takeIf { it.isNotBlank() }
            runCatching { lib.libvlc_media_decoder_info_release(d) }
            runCatching { enc.value?.let { lib.libvlc_media_decoder_info_release(it) } }
            description ?: name ?: configuredHwBackend()
        } catch (_: Throwable) { configuredHwBackend() }
    }

    // ── Callback interfaces ──────────────────────────────────────────────────
    // The Pointer parameters are nullable because libvlc passes a null `opaque` (and null
    // `userData` for events) when we registered the callbacks with a null context. Kotlin would
    // otherwise insert a non-null check on a null native argument and throw an NPE inside the
    // JNA callback trampoline.

    fun interface EventCallback : Callback {
        fun invoke(event: Pointer?, userData: Pointer?)
    }

    /**
     * libvlc log callback (`libvlc_log_cb`). The last parameter is a `va_list`: on every supported
     * 64-bit ABI it arrives as a pointer-sized value, which JNA surfaces as a [Pointer]. We feed it
     * (together with `fmt`) straight back into the C runtime's `vsnprintf` to recover the message.
     */
    fun interface LogCallback : Callback {
        fun invoke(data: Pointer?, level: Int, ctx: Pointer?, fmt: Pointer?, args: Pointer?)
    }

    fun interface VideoLockCallback : Callback {
        fun invoke(opaque: Pointer?, planes: Pointer?): Pointer?
    }

    fun interface VideoUnlockCallback : Callback {
        fun invoke(opaque: Pointer?, picture: Pointer?, planes: Pointer?)
    }

    fun interface VideoDisplayCallback : Callback {
        fun invoke(opaque: Pointer?, picture: Pointer?)
    }

    fun interface VideoFormatCallback : Callback {
        fun invoke(opaque: PointerByReference?, chroma: Pointer?, width: Pointer?, height: Pointer?, pitches: Pointer?, lines: Pointer?): Int
    }

    fun interface VideoCleanupCallback : Callback {
        fun invoke(opaque: Pointer?)
    }

    fun interface AudioPlayCallback : Callback {
        fun invoke(data: Pointer?, samples: Pointer?, count: Int, pts: Long)
    }

    fun interface AudioPauseCallback : Callback {
        fun invoke(data: Pointer?, pts: Long)
    }

    fun interface AudioResumeCallback : Callback {
        fun invoke(data: Pointer?, pts: Long)
    }

    fun interface AudioFlushCallback : Callback {
        fun invoke(data: Pointer?, pts: Long)
    }

    fun interface AudioDrainCallback : Callback {
        fun invoke(data: Pointer?)
    }

    fun interface AudioSetVolumeCallback : Callback {
        fun invoke(data: Pointer?, volume: Float, mute: Int)
    }

    fun interface AudioSetupCallback : Callback {
        fun invoke(data: PointerByReference?, format: Pointer?, rate: Pointer?, channels: Pointer?): Int
    }

    fun interface AudioCleanupCallback : Callback {
        fun invoke(data: Pointer?)
    }

    // ── Low-level libvlc native API ──────────────────────────────────────────

    interface LibVlcNative : Library {
        // Instance
        fun libvlc_new(argc: Int, argv: Pointer): Pointer
        fun libvlc_release(instance: Pointer)

        // Error
        fun libvlc_errmsg(): Pointer
        fun libvlc_clearerr()

        // Version
        fun libvlc_get_version(): Pointer

        // Media
        fun libvlc_media_new_location(instance: Pointer, url: String): Pointer
        fun libvlc_media_add_option(media: Pointer, option: String)
        fun libvlc_media_release(media: Pointer)

        // Media player
        fun libvlc_media_player_new(instance: Pointer): Pointer
        fun libvlc_media_player_release(player: Pointer)
        fun libvlc_media_player_set_media(player: Pointer, media: Pointer)
        fun libvlc_media_player_play(player: Pointer): Int
        fun libvlc_media_player_stop(player: Pointer)
        fun libvlc_media_player_set_pause(player: Pointer, pause: Int)
        fun libvlc_media_player_is_playing(player: Pointer): Int
        fun libvlc_media_player_is_seekable(player: Pointer): Int
        fun libvlc_media_player_can_pause(player: Pointer): Int
        fun libvlc_media_player_get_time(player: Pointer): Long
        fun libvlc_media_player_set_time(player: Pointer, time: Long)
        fun libvlc_media_player_get_length(player: Pointer): Long
        fun libvlc_media_player_get_state(player: Pointer): Int
        fun libvlc_media_player_get_fps(player: Pointer): Float
        fun libvlc_media_player_set_rate(player: Pointer, rate: Float): Int
        fun libvlc_media_player_get_rate(player: Pointer): Float
        // Slave (merged audio/video) inputs by full URI — added in libvlc 3.0.6; the string-option
        // :input-slave=... mangles URLs containing '&' (query params get truncated), which silently
        // breaks Bilibili DASH audio streams and the master clock with them.
        fun libvlc_media_player_add_slave(player: Pointer, type: Int, uri: String, select: Boolean): Int
        // Decoder info for F3 diagnostics (added in libvlc 3.0.7; libvlc allocates the structs,
        // released via libvlc_media_decoder_info_release).
        fun libvlc_media_player_get_video_decoder_info(player: Pointer, decoder: PointerByReference, encoder: PointerByReference): Int
        fun libvlc_media_decoder_info_release(decoder: Pointer)

        // Audio
        fun libvlc_audio_set_volume(player: Pointer, volume: Int): Int
        fun libvlc_audio_get_volume(player: Pointer): Int
        /**
         * Player-level mute, declared so the mapping can be probed at call sites.
         *
         * This is NOT the same knob as `libvlc_audio_set_volume(player, 0)`. Volume lives on the
         * `aout` instance and is therefore destroyed with it: the Android OpenSL ES `aout` is
         * rebuilt on every DASH fragment seek (19 rebuilds in one field log, 0 `destroying audio
         * output`), and the freshly built `integer_mixer` comes up at its own default — so a
         * volume-0 mute silently un-mutes itself. Mute is stored on the media player and is
         * re-applied by libvlc to whatever `aout` is current, which is why the UI mute button and
         * a 0 % slider are expressed through it.
         *
         * The VLC-Android AAR exports it, but the JNA `Native.load` is lenient about missing
         * symbols only until the first call, so [LibVlcMute] probes before use.
         */
        fun libvlc_audio_set_mute(player: Pointer, mute: Int)
        fun libvlc_audio_get_mute(player: Pointer): Int
        fun libvlc_audio_get_track_count(player: Pointer): Int
        fun libvlc_audio_get_track(player: Pointer): Int
        fun libvlc_audio_set_track(player: Pointer, track: Int): Int
        fun libvlc_audio_set_callbacks(player: Pointer, play: AudioPlayCallback, pause: AudioPauseCallback,
                                       resume: AudioResumeCallback, flush: AudioFlushCallback,
                                       drain: AudioDrainCallback, opaque: Pointer?)
        fun libvlc_audio_set_volume_callback(player: Pointer, setVolume: AudioSetVolumeCallback)
        fun libvlc_audio_set_format_callbacks(player: Pointer, setup: AudioSetupCallback, cleanup: AudioCleanupCallback)

        // Video
        fun libvlc_video_set_callbacks(player: Pointer, lock: VideoLockCallback, unlock: VideoUnlockCallback,
                                        display: VideoDisplayCallback, opaque: Pointer?)
        fun libvlc_video_set_format_callbacks(player: Pointer, setup: VideoFormatCallback, cleanup: VideoCleanupCallback)

        // Events
        fun libvlc_media_player_event_manager(player: Pointer): Pointer?
        fun libvlc_event_attach(eventManager: Pointer, eventType: Int, callback: EventCallback, userData: Pointer?): Int
        fun libvlc_event_detach(eventManager: Pointer, eventType: Int, callback: EventCallback, userData: Pointer?)

        // Logging (libvlc 3.x): routes libvlc's internal log messages to a callback so a
        // thread-empty errmsg() can be enriched with the real reason for an error.
        fun libvlc_log_set(instance: Pointer, cb: LogCallback?, data: Pointer?)
        fun libvlc_log_unset(instance: Pointer)
    }
}

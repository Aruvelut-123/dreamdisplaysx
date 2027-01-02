package com.dreamdisplaysx.media.player.ffmpeg

import com.dreamdisplaysx.util.OsInfo
import com.dreamdisplaysx.util.log.DreamLog
import com.dreamdisplaysx.util.natives.NativesDownloader
import org.bytedeco.javacpp.Loader
import java.io.File
import java.net.URL

/**
 * Hands the downloaded FFmpeg runtime to JavaCPP.
 *
 * Why this class exists at all
 * ---------------------------
 * The mod does not ship FFmpeg inside its jar; `NativesDownloader` fetches a
 * per-platform archive on first launch and extracts it next to the LibVLC
 * runtime. JavaCPP, however, only ever finds a library through one of these
 * routes, and every other one was measured and rejected:
 *
 * | route                                   | measured result                        |
 * |-----------------------------------------|----------------------------------------|
 * | `platform.library.path`                 | compile/link only, never searched      |
 * | `platform.preloadpath`                  | never searched                         |
 * | `org.bytedeco.javacpp.cachedir`         | only decides where extraction happens  |
 * | `System.setProperty("java.library.path")`| ignored: read once at JVM start       |
 * | reflecting ClassLoader.sys_paths/usr_paths| fields removed in JDK 9+             |
 * | reflecting the system loader's `ucp`    | works, but needs `--add-opens`         |
 * | `System.load(absolutePath)`             | loads the object, Loader still misses  |
 * | **writing `Loader.foundLibraries`**     | **works, no JVM flags required**       |
 *
 * The last one is used because `org.bytedeco.javacpp` is a plain, unnamed-module
 * jar: reflecting into its own package-private static needs no `--add-opens`, so
 * a mod can do it on any launcher without touching the user's JVM arguments.
 *
 * The map JavaCPP fills when it loads from the classpath was dumped and its key
 * spelling recorded, which is what [libraryKey] reproduces:
 *
 * ```
 * libjniavutil.so      -> jniavutil          (unversioned file)
 * libavcodec.so.62     -> avcodec@.62        (suffix kept verbatim)
 * libavcodec.62.dylib  -> avcodec@.62
 * avcodec-62.dll       -> avcodec@.62
 * ```
 *
 * A wrong key silently does nothing — JavaCPP simply reports "no jniavcodec in
 * java.library.path" — so [libraryKey] is unit-tested against real file names
 * from all three platforms.
 */
internal object FfmpegNatives {

    private val logger = DreamLog.of("FfmpegNatives")

    /** Guards against registering twice and against re-entrant probing. */
    @Volatile
    private var installed = false

    /** Library stems of the JavaCPP / FFmpeg JNI shims bundled for non-Windows platforms. */
    private val JNI_SHIM_STEMS = listOf(
        "jniavcodec",
        "jniavdevice",
        "jniavfilter",
        "jniavformat",
        "jniavutil",
        "jniswresample",
        "jniswscale",
        "jnijavacpp",
    )

    /**
     * Versioned `platform.link` keys the bytedeco presets ask JavaCPP for (the
     * FFmpeg 8.1.2 / JavaCPP 1.5.14 ABI). Android's runtime archive ships the
     * FFmpeg libraries unversioned (`libavutil.so`), so the unversioned key has
     * to be aliased to the versioned spelling too; otherwise JavaCPP never
     * loads the FFmpeg objects and the JNI shim's `DT_NEEDED libavutil.so`
     * fails to resolve, surfacing as "no jniavutil in java.library.path".
     */
    private val FFMPEG_VERSIONED_LINK_ALIASES = mapOf(
        "avutil" to "avutil@.60",
        "avcodec" to "avcodec@.62",
        "avformat" to "avformat@.62",
        "avdevice" to "avdevice@.62",
        "avfilter" to "avfilter@.11",
        "swresample" to "swresample@.6",
        "swscale" to "swscale@.9",
    )

    /**
     * Registers the downloaded runtime with JavaCPP, once.
     *
     * Returns `true` when a runtime directory was found and at least one library
     * registered. Returns `false` on a build that carries no downloaded runtime
     * (then the caller must stay on the libvlc path rather than fail).
     */
    fun install(): Boolean {
        if (installed) return true
        return synchronized(this) {
            if (installed) return true
            val dir = runtimeDir()
            if (dir == null) {
                logger.info(
                    "No extracted FFmpeg runtime ({} unset or empty); " +
                        "FFmpeg playback will be unavailable",
                    NativesDownloader.FFMPEG_DIR_PROPERTY,
                )
                return false
            }
            ensureBundledJniShims(dir)
            val count = try {
                register(dir)
            } catch (e: Throwable) {
                logger.warn("Could not register the FFmpeg runtime at {}", dir, e)
                return false
            }
            if (count == 0) {
                logger.warn("FFmpeg runtime at {} holds no loadable library", dir)
                return false
            }
            logger.info("Registered {} FFmpeg libraries from {}", count, dir)
            installed = true
            // 运行时就绪后再接管 FFmpeg 的日志回调——av_log 要用到 libavutil 的符号，
            // 没注册成功之前调用会直接崩。
            FfmpegLog.install()
            true
        }
    }

    /** The extracted runtime directory, or `null` when this build/platform has none. */
    private fun runtimeDir(): File? {
        val path = System.getProperty(NativesDownloader.FFMPEG_DIR_PROPERTY) ?: return null
        if (path.isBlank()) return null
        val dir = File(path)
        return if (dir.isDirectory) dir else null
    }

    /**
     * Short runtime description for the F3 debug overlay, e.g. `ffmpeg 8.1.2 (avcodec 62)`.
     * `null` until [install] succeeded. Never touches native code unless the runtime is
     * already installed, so it is safe to call from the render thread.
     */
    @Volatile
    private var versionCache: String? = null

    val runtimeVersion: String?
        get() {
            versionCache?.let { return it }
            if (!installed) return null
            val value = runCatching {
                val avutil = org.bytedeco.ffmpeg.global.avutil.avutil_version()
                val avcodec = org.bytedeco.ffmpeg.global.avcodec.avcodec_version()
                "ffmpeg %d.%d.%d (avcodec %d)".format(
                    (avutil shr 16) and 0xFF, (avutil shr 8) and 0xFF, avutil and 0xFF,
                    (avcodec shr 16) and 0xFF,
                )
            }.getOrNull()
            versionCache = value
            return value
        }

    /**
     * Writes every shared object in [dir] into `Loader.foundLibraries`.
     *
     * The map is JavaCPP's own record of "where this library lives"; filling it
     * is exactly what a classpath load would have done, except the bytes come
     * from the downloader's directory instead of a jar entry.
     */
    private fun register(dir: File): Int {
        val field = Loader::class.java.getDeclaredField("foundLibraries")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val found = field.get(null) as MutableMap<String, Array<URL>>

        val files = dir.listFiles() ?: return 0
        var count = 0
        for (file in files) {
            if (!file.isFile) continue
            val key = libraryKey(file.name) ?: continue
            val urls = arrayOf(file.toURI().toURL())
            found[key] = urls
            abiAliasFor(key)?.let { alias -> found[alias] = urls }
            // Windows presets preload the DLL stem (e.g. avutil-60), while
            // platform.link uses the versioned key (avutil@.60).
            if (file.name.endsWith(".dll")) {
                found[file.name.removeSuffix(".dll")] = urls
            }
            count++
        }
        return count
    }

    /**
     * Maps a shared-object file name to the key JavaCPP uses.
     *
     * Returns `null` for anything that is not a loadable library (the bytedeco
     * archives also carry `ffmpeg` / `ffprobe` executables and json descriptors).
     *
     * Pure and side-effect free on purpose: the media module's unit tests cannot
     * load native code, but they can (and do) exercise this mapping.
     */
    internal fun libraryKey(fileName: String): String? {
        val name = fileName.substringAfterLast('/')
        return when {
            name.endsWith(".dll") -> keyForDll(name)
            name.endsWith(".dylib") -> keyForDylib(name)
            name.contains(".so") -> keyForElf(name)
            else -> null
        }
    }

    /**
     * Versioned JavaCPP link key for an FFmpeg library key, or `null` when [key]
     * needs no alias.
     *
     * Handles two archive layouts this project consumes:
     * - Android ships unversioned files (`libavutil.so`) -> key `avutil` -> alias `avutil@.60`
     * - Linux source builds ship full-version files (`libavutil.so.60.26.102`, the
     *   `.so.60` symlink is not copied) -> key `avutil@.60.26.102` -> alias `avutil@.60`
     *
     * The JavaCPP presets always link by the major-version key (`avutil@.60`).
     */
    internal fun abiAliasFor(key: String): String? {
        FFMPEG_VERSIONED_LINK_ALIASES[key]?.let { return it }
        val at = key.indexOf('@')
        if (at <= 0) return null
        val target = FFMPEG_VERSIONED_LINK_ALIASES[key.substring(0, at)] ?: return null
        val major = target.substringAfter('@') // ".60"
        val suffix = key.substring(at + 1)     // ".60.26.102"
        return if (suffix == major) null else if (suffix.startsWith("$major.")) target else null
    }

    /** `libjniavutil.so` -> `jniavutil`, `libavcodec.so.62` -> `avcodec@.62`. */
    private fun keyForElf(name: String): String? {
        val idx = name.indexOf(".so")
        if (idx <= 0) return null
        val head = stripLibPrefix(name.substring(0, idx))
        if (head.isEmpty()) return null
        val suffix = name.substring(idx + 3)
        // ".so" is only the ELF marker when nothing follows it or when what
        // follows is a numeric ABI version (".so.62"). A file such as
        // "config.something" contains ".so" too, and reporting it as the library
        // "config" would register a descriptor as if it were loadable.
        return when {
            suffix.isEmpty() -> head
            // JavaCPP's own key was recorded as "avcodec@.62": dot kept verbatim.
            suffix.startsWith(".") && suffix.substring(1).all { it.isDigit() || it == '.' } -> "$head@$suffix"
            else -> null
        }
    }

    /** `libavcodec.62.dylib` -> `avcodec@.62`, `libjniavcodec.dylib` -> `jniavcodec`. */
    private fun keyForDylib(name: String): String? {
        val base = name.removeSuffix(".dylib")
        val dot = base.lastIndexOf('.')
        if (dot > 0 && base.substring(dot + 1).all { it.isDigit() }) {
            val head = stripLibPrefix(base.substring(0, dot))
            if (head.isEmpty()) return null
            return "$head@.${base.substring(dot + 1)}"
        }
        val head = stripLibPrefix(base)
        return head.ifEmpty { null }
    }

    /** `avcodec-62.dll` -> `avcodec@.62`, `libwinpthread-1.dll` -> `libwinpthread@.1`. */
    private fun keyForDll(name: String): String? {
        val base = name.removeSuffix(".dll")
        val dash = base.lastIndexOf('-')
        if (dash > 0 && base.substring(dash + 1).all { it.isDigit() }) {
            // Windows archives are not lib-prefixed, but strip it anyway so a
            // hypothetical lib-prefixed DLL keys the same way as the others.
            val head = stripLibPrefix(base.substring(0, dash))
            if (head.isEmpty()) return null
            return "$head@.${base.substring(dash + 1)}"
        }
        val head = stripLibPrefix(base)
        return head.ifEmpty { null }
    }

    private fun stripLibPrefix(s: String): String = if (s.startsWith("lib")) s.substring(3) else s

    /**
     * Platform string JavaCPP uses to locate a library inside a jar, e.g.
     * `linux-arm64`. Mirrors [Loader.getPlatform] for the platforms this mod
     * supports, but is derived from [OsInfo] so it stays consistent with the
     * directory names the downloader writes.
     */
    internal fun platformDirName(): String {
        val os = when {
            OsInfo.isAndroid -> "android"
            OsInfo.isWindows -> "windows"
            OsInfo.isMac -> "macosx"
            else -> "linux"
        }
        val arch = when {
            OsInfo.isArm64 -> "arm64"
            OsInfo.isX86 -> "x86"
            else -> "x86_64"
        }
        return "$os-$arch"
    }

    /**
     * Copies the JavaCPP JNI shims bundled inside the mod jar into [dir] when the
     * downloaded runtime archive does not already contain them.
     *
     * The non-Windows FFmpeg archives built by `native/ffmpeg/build.sh` only carry
     * the FFmpeg shared objects; the JavaCPP presets additionally need their JNI
     * wrappers (`libjni*.so/.dylib` plus JavaCPP's `libjnijavacpp`). They are
     * copied next to the FFmpeg libraries so the wrappers' `$ORIGIN` /
     * `@loader_path` runpath resolves `libavutil.so.60` etc. from that directory.
     */
    private fun ensureBundledJniShims(dir: File) {
        val platform = platformDirName()
        if (platform.startsWith("windows-")) return
        var extracted = 0
        for (stem in JNI_SHIM_STEMS) {
            val resource = bundledJniShimResource(platform, stem) ?: continue
            val fileName = resource.substringAfterLast('/')
            val target = File(dir, fileName)
            if (target.isFile && target.length() > 0L) continue
            val stream = runCatching { javaClass.getResourceAsStream("/$resource") }.getOrNull() ?: continue
            try {
                val tmp = File(dir, "$fileName.tmp")
                stream.use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                extracted++
            } catch (t: Throwable) {
                logger.warn("Could not extract bundled JNI shim {} into {}: {}", fileName, dir, t.message)
            }
        }
        if (extracted > 0) {
            logger.info("Extracted {} bundled JavaCPP JNI shims into {}", extracted, dir)
        }
    }

    /**
     * Classpath resource of a bundled JNI shim inside the mod jar, mirroring
     * bytedeco's classifier-jar layout: desktop jars keep
     * `org/bytedeco/{ffmpeg,javacpp}/<platform>/`, Android keeps `lib/<abi>/`.
     * Returns `null` for Windows, whose runtime archives ship their own JNI DLLs.
     */
    internal fun bundledJniShimResource(platform: String, stem: String): String? {
        if (platform.startsWith("windows-")) return null
        val suffix = if (platform.startsWith("macosx-")) "dylib" else "so"
        val fileName = "lib$stem.$suffix"
        val androidAbi = when (platform) {
            "android-arm64" -> "arm64-v8a"
            "android-x86_64" -> "x86_64"
            else -> null
        }
        if (androidAbi != null) return "lib/$androidAbi/$fileName"
        val group = if (stem == "jnijavacpp") "javacpp" else "ffmpeg"
        return "org/bytedeco/$group/$platform/$fileName"
    }
}

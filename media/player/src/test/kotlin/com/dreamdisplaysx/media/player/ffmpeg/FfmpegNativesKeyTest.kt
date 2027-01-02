package com.dreamdisplaysx.media.player.ffmpeg

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Pins the file-name → JavaCPP key mapping used by [FfmpegNatives].
 *
 * This is the part of the FFmpeg natives path that can be verified without a
 * device: a wrong key does not throw, it silently leaves the library
 * unregistered and playback later dies with "no jniavcodec in
 * java.library.path" on a user's machine. The expected values below were not
 * derived from the naming rules — they were dumped from `Loader.foundLibraries`
 * after a real classpath load of each platform's archive.
 */
class FfmpegNativesKeyTest {

    // ── Android / Linux (ELF) ───────────────────────────────────────────────

    @Test
    fun `unversioned elf libraries keep the plain name`() {
        assertEquals("jniavcodec", FfmpegNatives.libraryKey("libjniavcodec.so"))
        assertEquals("jniavutil", FfmpegNatives.libraryKey("libjniavutil.so"))
        assertEquals("avcodec", FfmpegNatives.libraryKey("libavcodec.so"))
    }

    @Test
    fun `versioned elf libraries keep the dotted suffix`() {
        // Measured key from a real load: "avcodec@.62", not "avcodec@62".
        assertEquals("avcodec@.62", FfmpegNatives.libraryKey("libavcodec.so.62"))
        assertEquals("avutil@.60", FfmpegNatives.libraryKey("libavutil.so.60"))
        assertEquals("swresample@.6", FfmpegNatives.libraryKey("libswresample.so.6"))
        assertEquals("swscale@.9", FfmpegNatives.libraryKey("libswscale.so.9"))
    }

    @Test
    fun `elf companions that are not ffmpeg still key correctly`() {
        // The Linux archives carry ALSA / VA-API / Raspberry Pi userland libs.
        assertEquals("asound@.2", FfmpegNatives.libraryKey("libasound.so.2"))
        assertEquals("va-drm@.2", FfmpegNatives.libraryKey("libva-drm.so.2"))
        assertEquals("vcos", FfmpegNatives.libraryKey("libvcos.so"))
        assertEquals("vchiq_arm", FfmpegNatives.libraryKey("libvchiq_arm.so"))
    }

    // ── macOS (Mach-O) ─────────────────────────────────────────────────────

    @Test
    fun `macho libraries use the trailing version as a suffix`() {
        assertEquals("avcodec@.62", FfmpegNatives.libraryKey("libavcodec.62.dylib"))
        assertEquals("avutil@.60", FfmpegNatives.libraryKey("libavutil.60.dylib"))
        assertEquals("atomic@.1", FfmpegNatives.libraryKey("libatomic.1.dylib"))
    }

    @Test
    fun `macho libraries without a version keep the plain name`() {
        assertEquals("jniavcodec", FfmpegNatives.libraryKey("libjniavcodec.dylib"))
        assertEquals("jniswscale", FfmpegNatives.libraryKey("libjniswscale.dylib"))
    }

    // ── Windows (PE) ───────────────────────────────────────────────────────

    @Test
    fun `windows libraries are not lib prefixed and use a dashed version`() {
        assertEquals("avcodec@.62", FfmpegNatives.libraryKey("avcodec-62.dll"))
        assertEquals("avutil@.60", FfmpegNatives.libraryKey("avutil-60.dll"))
        assertEquals("swresample@.6", FfmpegNatives.libraryKey("swresample-6.dll"))
    }

    @Test
    fun `windows shims and companions key without a leading lib`() {
        assertEquals("jniavcodec", FfmpegNatives.libraryKey("jniavcodec.dll"))
        assertEquals("jniswresample", FfmpegNatives.libraryKey("jniswresample.dll"))
        assertEquals("winpthread@.1", FfmpegNatives.libraryKey("libwinpthread-1.dll"))
    }

    // ── Non-library entries ────────────────────────────────────────────────

    @Test
    fun `the command line tools and json descriptors are skipped`() {
        // The bytedeco archives carry `ffmpeg` / `ffprobe` binaries and
        // reflect-config.json; registering those would be pointless at best.
        assertNull(FfmpegNatives.libraryKey("ffmpeg"))
        assertNull(FfmpegNatives.libraryKey("ffprobe"))
        assertNull(FfmpegNatives.libraryKey("ffmpeg.exe"))
        assertNull(FfmpegNatives.libraryKey("jni-config.json"))
        assertNull(FfmpegNatives.libraryKey("reflect-config.json"))
        assertNull(FfmpegNatives.libraryKey("resource-config.json"))
    }

    @Test
    fun `a directory prefix is ignored`() {
        assertEquals("avcodec@.62", FfmpegNatives.libraryKey("/tmp/ffmpeg/libavcodec.so.62"))
        assertEquals("jniavcodec", FfmpegNatives.libraryKey("C:/natives/jniavcodec.dll"))
    }

    @Test
    fun `a file that only mentions so later in its name is not misparsed`() {
        // ".so" must be the ELF marker, not any occurrence: "config.something" is
        // a descriptor, and a bare ".so"-less name is not a library at all.
        assertNull(FfmpegNatives.libraryKey("config.something"))
        assertNull(FfmpegNatives.libraryKey("lib.so"))
    }

    // ── Bundled JavaCPP JNI shim resources ─────────────────────────────────

    @Test
    fun `desktop jni shims use the bytedeco resource layout`() {
        assertEquals(
            "org/bytedeco/ffmpeg/linux-x86_64/libjniavutil.so",
            FfmpegNatives.bundledJniShimResource("linux-x86_64", "jniavutil"),
        )
        assertEquals(
            "org/bytedeco/javacpp/linux-x86_64/libjnijavacpp.so",
            FfmpegNatives.bundledJniShimResource("linux-x86_64", "jnijavacpp"),
        )
        assertEquals(
            "org/bytedeco/ffmpeg/macosx-arm64/libjniavcodec.dylib",
            FfmpegNatives.bundledJniShimResource("macosx-arm64", "jniavcodec"),
        )
        assertEquals(
            "org/bytedeco/javacpp/macosx-arm64/libjnijavacpp.dylib",
            FfmpegNatives.bundledJniShimResource("macosx-arm64", "jnijavacpp"),
        )
    }

    @Test
    fun `android jni shims use the abi resource layout`() {
        assertEquals(
            "lib/arm64-v8a/libjniavutil.so",
            FfmpegNatives.bundledJniShimResource("android-arm64", "jniavutil"),
        )
        assertEquals(
            "lib/x86_64/libjnijavacpp.so",
            FfmpegNatives.bundledJniShimResource("android-x86_64", "jnijavacpp"),
        )
    }

    @Test
    fun `windows jni shims come from the native runtime archive`() {
        assertNull(FfmpegNatives.bundledJniShimResource("windows-x86_64", "jniavutil"))
        assertNull(FfmpegNatives.bundledJniShimResource("windows-arm64", "jniavcodec"))
    }

    // ── Android unversioned runtime libraries ───────────────────────────────

    @Test
    fun `unversioned FFmpeg libraries also register their versioned JavaCPP link names`() {
        // Android's runtime archive contains libavutil.so (no .60 suffix), but
        // the presets look up avutil@.60; without the alias JavaCPP never loads
        // the FFmpeg object and the JNI shim cannot resolve DT_NEEDED libavutil.so.
        assertEquals("avutil@.60", FfmpegNatives.abiAliasFor("avutil"))
        assertEquals("avcodec@.62", FfmpegNatives.abiAliasFor("avcodec"))
        assertEquals("avformat@.62", FfmpegNatives.abiAliasFor("avformat"))
        assertEquals("avdevice@.62", FfmpegNatives.abiAliasFor("avdevice"))
        assertEquals("avfilter@.11", FfmpegNatives.abiAliasFor("avfilter"))
        assertEquals("swresample@.6", FfmpegNatives.abiAliasFor("swresample"))
        assertEquals("swscale@.9", FfmpegNatives.abiAliasFor("swscale"))
    }

    @Test
    fun `versioned FFmpeg keys and JavaCPP shims have no link alias`() {
        assertNull(FfmpegNatives.abiAliasFor("avutil@.60"))
        assertNull(FfmpegNatives.abiAliasFor("jniavutil"))
        assertNull(FfmpegNatives.abiAliasFor("jnijavacpp"))
    }

    @Test
    fun `full version ELF keys from the Linux runtime archive alias to the major ABI key`() {
        // The Linux release archive carries libavutil.so.60.26.102 (full version,
        // no .so.60 symlink), while the presets ask for avutil@.60.
        assertEquals("avutil@.60", FfmpegNatives.abiAliasFor("avutil@.60.26.102"))
        assertEquals("avcodec@.62", FfmpegNatives.abiAliasFor("avcodec@.62.28.102"))
        assertEquals("avformat@.62", FfmpegNatives.abiAliasFor("avformat@.62.12.102"))
        assertEquals("avdevice@.62", FfmpegNatives.abiAliasFor("avdevice@.62.3.102"))
        assertEquals("avfilter@.11", FfmpegNatives.abiAliasFor("avfilter@.11.14.102"))
        assertEquals("swresample@.6", FfmpegNatives.abiAliasFor("swresample@.6.3.102"))
        assertEquals("swscale@.9", FfmpegNatives.abiAliasFor("swscale@.9.5.102"))
    }

    @Test
    fun `unrelated or mismatched versioned libraries get no link alias`() {
        assertNull(FfmpegNatives.abiAliasFor("avutil@.61.0.0"))
        assertNull(FfmpegNatives.abiAliasFor("avutil@.60foo"))
        assertNull(FfmpegNatives.abiAliasFor("sqlite@.3"))
    }
}

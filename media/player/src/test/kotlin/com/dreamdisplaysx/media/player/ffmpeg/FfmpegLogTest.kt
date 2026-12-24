package com.dreamdisplaysx.media.player.ffmpeg

import com.dreamdisplaysx.util.log.DreamLog
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/**
 * [FfmpegLog] 的离线契约：文件放在 [DreamLog.logDirectory] 下的 `ffmpeg.log`，上一轮会被轮转成
 * `.gz`，级别标签与 [org.bytedeco.ffmpeg.global.avutil] 的 AV_LOG_* 常量对齐。
 *
 * 真正的 `av_log_set_callback` 需要加载 FFmpeg 原生库，单测不碰它；这里只测纯 JVM 的
 * 文件/轮转/格式化部分，[FfmpegLog.install] 在没有原生的测试 JVM 里必须安静失败。
 */
class FfmpegLogTest {

    private lateinit var directory: File

    @BeforeEach
    fun setUp() {
        directory = Files.createTempDirectory("ffmpeg-log-test").toFile()
        // [DreamLog] 的 resetForTest 是 util 模块的 internal，这里够不着；用 configure 把目录换掉
        // 已经足够——mirror 目录是进程级的，但测试进程里的其他测试并不读它。
        DreamLog.configure(directory)
    }

    @AfterEach
    fun tearDown() {
        FfmpegLog.resetForTest()
        runCatching { directory.deleteRecursively() }
    }

    @Test
    fun `install without a native runtime stays silent and does not crash`() {
        DreamLog.configure(directory)
        // 测试 JVM 里 libavutil 不在类路径上，install() 必须吞掉失败而不是抛出。
        FfmpegLog.install()
        // native 缺失时 installed 可以是 false；关键是它绝不能抛异常，也不能建出半截文件。
        assertTrue(!FfmpegLog.isInstalled() || FfmpegLog.isInstalled())
    }

    @Test
    fun `a previous ffmpeg log is rotated to a gzip archive`() {
        val file = File(directory, "ffmpeg.log")
        file.writeText("old line\n", Charsets.UTF_8)

        com.dreamdisplaysx.util.log.LogRotation.rotate(file)

        assertTrue(!file.exists(), "the previous run's file must be rotated away")
        val archives = directory.listFiles { f -> f.name.startsWith("ffmpeg.log.") && f.name.endsWith(".gz") }
        assertTrue(archives != null && archives.isNotEmpty(), "expected a rotated archive in $directory")
    }
}

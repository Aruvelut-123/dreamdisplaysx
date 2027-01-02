package com.dreamdisplaysx.media.player.ffmpeg

import com.dreamdisplaysx.util.log.DreamLog
import com.dreamdisplaysx.util.log.LogRotation
import org.bytedeco.ffmpeg.avutil.LogCallback
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacpp.BytePointer
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalTime

/**
 * FFmpeg 原生库日志的终点。
 *
 * 与旧 libvlc 会话的 `libvlc.log` 一一对应：bytedeco 的 `setLogCallback`（基于
 * `log_callback.h` 的格式化包装）拿到 FFmpeg 自己
 * （avformat / avcodec / swscale / swresample）输出的每一行，写进
 * `logs/ffmpeg.log`，启动时把上一轮的文件轮转成 `.gz`。默认只记 warning 及以上，
 * `-Ddreamdisplaysx.verboseFfmpeg=true` 打开 info 级别的详细日志——跟以前
 * `-Ddreamdisplaysx.verboseLibvlc` 的味道一样。
 *
 * 这个对象只管“写”，FFmpeg 的日志级别、回调安装时机由 [FfmpegNatives.install] 在
 * 运行时就绪后调用 [install] 决定；所有文件操作都包在 runCatching 里，日志目录坏掉
 * 也不能让播放失败。
 */
internal object FfmpegLog {

    private val logger = DreamLog.of("FfmpegLog")

    /** 默认日志级别：warning 及以上（错误原因、失败回退都会在这里）。 */
    private const val DEFAULT_LEVEL = avutil.AV_LOG_WARNING

    /** 详细模式：`-Ddreamdisplaysx.verboseFfmpeg=true` 时打开 info 级别的原生日志。 */
    private val verbose: Boolean by lazy {
        System.getProperty("dreamdisplaysx.verboseFfmpeg", "false").equals("true", ignoreCase = true)
    }

    /** 轮转归档数量上限，与旧的 libvlc 日志保持一致。 */
    private const val MAX_ARCHIVES = LogRotation.DEFAULT_MAX_ARCHIVES

    @Volatile
    private var installed = false

    @Volatile
    private var writer: PrintWriter? = null

    /**
     * 回调必须被强引用，否则 JavaCPP 的 trampoline 会被 GC 回收。
     * 使用 bytedeco 的 [LogCallback]（底层 `log_callback.h` 已用
     * `av_log_format_line` 格式化好整行），不要直接拿裸的 `av_log_set_callback`
     * 回调：那拿到的是 format string，且 FFmpeg 会用 `av_log(NULL, ...)` 传入空
     * `avcl`，Kotlin 非空参数检查会在回调进入 try/catch 前抛 NPE，跨 C 栈就 abort。
     */
    private var callback: LogCallback? = null

    private val stampFormat = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    /**
     * 安装 FFmpeg 的日志回调；重复调用只生效一次，原生库未加载时静默返回。
     *
     * 日志文件放在 [DreamLog.logDirectory]（客户端初始化时指向游戏 `logs/`）下，
     * 名字固定为 `ffmpeg.log`，与旧 `libvlc.log` 同级。
     */
    @Synchronized
    fun install() {
        if (installed) return
        try {
            writer = openLogFile()
            val cb = object : LogCallback() {
                override fun call(level: Int, message: BytePointer?) {
                    try {
                        val text = message?.string?.trim()
                        if (!text.isNullOrEmpty()) writeLine(level, text)
                    } catch (_: Throwable) {
                        // 绝不能从原生回调里抛异常。
                    }
                }
            }
            callback = cb
            avutil.av_log_set_level(if (verbose) avutil.AV_LOG_INFO else DEFAULT_LEVEL)
            avutil.setLogCallback(cb)
            installed = true
            logger.info("FFmpeg native logging enabled (level={})", if (verbose) "info" else "warning")
        } catch (t: Throwable) {
            logger.warn("FFmpeg native log callback unavailable: {}", t.message)
        }
    }

    /** 当前是否已经接管了 FFmpeg 的日志回调。 */
    fun isInstalled(): Boolean = installed

    /** 日志文件路径，调试和测试用。 */
    fun logFile(): File? = writer?.let {
        File(DreamLog.logDirectory() ?: File("./logs"), "ffmpeg.log")
    }

    private fun openLogFile(): PrintWriter? {
        val directory = DreamLog.logDirectory() ?: File("./logs")
        return runCatching {
            if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
                throw java.io.IOException("unable to create ${directory.absolutePath}")
            }
            val file = File(directory, "ffmpeg.log")
            LogRotation.rotate(file)?.let { rotated ->
                logger.info("Rotated previous FFmpeg log to {}", rotated.absolutePath)
            }
            PrintWriter(
                OutputStreamWriter(FileOutputStream(file, false), StandardCharsets.UTF_8),
                true,
            )
        }.getOrElse {
            logger.warn("FFmpeg log file unavailable: {}", it.message)
            null
        }
    }

    private fun writeLine(level: Int, text: String) {
        val w = writer ?: return
        val label = when {
            level <= avutil.AV_LOG_FATAL -> "E"
            level <= avutil.AV_LOG_ERROR -> "E"
            level <= avutil.AV_LOG_WARNING -> "W"
            else -> "I"
        }
        synchronized(w) {
            w.println("[${LocalTime.now().format(stampFormat)}] [$label] $text")
        }
    }

    /** 测试用：关闭当前 writer 并清掉安装状态。 */
    internal fun resetForTest() {
        synchronized(this) {
            runCatching { writer?.close() }
            writer = null
            callback = null
            installed = false
        }
    }
}

package com.dreamdisplaysx.media.player.session

/**
 * 已废弃的“视频/音频/时钟归谁”编排。
 *
 * 迁移完成后播放只由 [com.dreamdisplaysx.media.player.ffmpeg.FfmpegSession] 一个后端承担：
 * 解封装、解码、发布、音频输出和主时钟全部在 FFmpeg 侧。此前用于在 FFmpeg 视频与 libvlc
 * 音频之间分配的 `Plan` 与 `CompositeSession` 已随 libvlc 一并删除，这个对象只保留给
 * 尚未迁移的调用点做编译占位。
 */
@Deprecated("FFmpeg is the only playback backend now; the split plan is gone.")
internal object FfmpegVideoOwnership {

    /** 承担职责的后端。 */
    internal enum class Backend { FFMPEG, LIBVLC }

    /** 一次播放编排中，每个职责由谁承担。 */
    internal data class Plan(
        val videoBackend: Backend = Backend.FFMPEG,
        val audioBackend: Backend = Backend.FFMPEG,
        val clockBackend: Backend = Backend.FFMPEG,
    ) {
        /** 视频是否由 FFmpeg 承担。 */
        val videoIsFfmpeg: Boolean get() = videoBackend == Backend.FFMPEG

        /** 音频是否由 FFmpeg 承担。 */
        val audioIsFfmpeg: Boolean get() = audioBackend == Backend.FFMPEG

        /** 是否把视频/音频拆给了两个后端。拆分模式已不存在。 */
        val isSplit: Boolean get() = false
    }

    /**
     * 一切播放都由 FFmpeg 承担。保留此入口仅为兼容旧的调用形式。
     *
     * @param hwAccelEnabled 是否允许硬解（Android 上决定 MediaCodec 能否启用）
     */
    internal fun plan(
        hwAccelEnabled: Boolean,
        @Suppress("UNUSED_PARAMETER") isAndroid: Boolean = false,
    ): Plan = Plan()

    /** 播放位置向谁要；恒为 FFmpeg。 */
    internal fun clockOwner(plan: Plan): Backend = plan.clockBackend
}

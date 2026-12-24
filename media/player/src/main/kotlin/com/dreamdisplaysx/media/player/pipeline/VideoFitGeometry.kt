package com.dreamdisplaysx.media.player.pipeline

import com.dreamdisplaysx.api.media.model.StretchMode

/**
 * 缩放后的视频窗口在显示纹理里的摆放，以及源尺寸对纹理尺寸的封顶规则。
 *
 * 这些规则以前挂在 libvlc 会话的伴生对象上；视频后端换成 FFmpeg 之后，它们与后端无关：
 * 渲染管线仍按它们摆放画面，把源缩到纹理以内可以少搬一些像素。因此抽成独立的纯对象，
 * 不依赖原生库，`VideoFitGeometryTest` 可以直接钉住几何不变量。
 */
internal object VideoFitGeometry {

    /** One placement of a scaled video window. */
    internal data class FitWindow(val fitW: Int, val fitH: Int, val offX: Int, val offY: Int)

    /**
     * 返回在 [targetW]x[targetH] 的纹理上承载 [srcW]x[srcH] 源时要请求的尺寸，缩不缩都行时
     * 返回 `null`。
     *
     * 保持宽高比，以免在渲染器自己的 letterbox/crop 阶段之前就把画面拉歪。与目标相差 10%
     * 以内的源保持原样，免得 1920x1080 的源在 1080x1080 纹理上被无谓地重采样两次。
     */
    internal fun capToTexture(srcW: Int, srcH: Int, targetW: Int, targetH: Int): Pair<Int, Int>? {
        if (srcW <= 0 || srcH <= 0 || targetW <= 0 || targetH <= 0) return null
        // 按长边比较：竖屏源（1080x1920）按宽度判断会被跳过，结果每帧都要整面降采样
        val srcLong = maxOf(srcW, srcH)
        val dstLong = maxOf(targetW, targetH)
        if (srcLong <= dstLong * 1.1) return null
        val scale = dstLong.toDouble() / srcLong
        val w = (srcW * scale).toInt().coerceAtLeast(2)
        val h = (srcH * scale).toInt().coerceAtLeast(2)
        if (w >= srcW || h >= srcH) return null
        return (w - (w % 2)) to (h - (h % 2))
    }

    /**
     * [srcW]x[srcH] 的源在 [dstW]x[dstH] 的目标里按 [mode] 摆放的位置。
     *
     * [FitWindow.fitW]/[FitWindow.fitH] 是缩放后的窗口（不小于 1）。CROP 时它比目标更大，
     * 此时 [FitWindow.offX]/[FitWindow.offY] 为负，表示画面在两侧溢出并由调用方裁掉。
     */
    internal fun fitWindow(mode: StretchMode, srcW: Int, srcH: Int, dstW: Int, dstH: Int): FitWindow {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return FitWindow(dstW, dstH, 0, 0)
        if (mode == StretchMode.STRETCH) return FitWindow(dstW, dstH, 0, 0)
        val srcAspect = srcW.toDouble() / srcH
        val dstAspect = dstW.toDouble() / dstH
        val fitW: Int
        val fitH: Int
        if (mode == StretchMode.LETTERBOX) {
            // Scale to fit inside the destination.
            val scale = if (srcAspect > dstAspect) dstW.toDouble() / srcW else dstH.toDouble() / srcH
            fitW = (srcW * scale).toInt().coerceIn(1, dstW)
            fitH = (srcH * scale).toInt().coerceIn(1, dstH)
        } else { // CROP: scale to cover, the overflow is cropped away by the caller.
            val scale = if (srcAspect > dstAspect) dstH.toDouble() / srcH else dstW.toDouble() / srcW
            fitW = (srcW * scale).toInt().coerceAtLeast(dstW)
            fitH = (srcH * scale).toInt().coerceAtLeast(dstH)
        }
        return FitWindow(fitW, fitH, (dstW - fitW) / 2, (dstH - fitH) / 2)
    }
}

/** Verdict of a seek-landing clock-sample pair. */
internal enum class SeekLanding { LANDED, DROPPED, FLUSHING }

/**
 * 把相隔 [SEEK_VERIFY_SAMPLE_GAP_NANOS] 取到的两个视频时钟样本（ms）拿来与跳转目标
 * [targetMs] 比对，判断这次跳转是否真的生效。
 *
 * - [SeekLanding.LANDED]：任一样本落在 [toleranceMs] 以内——跳转到位，正常恢复播放。
 * - [SeekLanding.DROPPED]：时钟明显前进却离目标仍远——跳转前的旧时间轴还在播，
 *   应该再写一次目标位置。
 * - [SeekLanding.FLUSHING]：时钟基本没动、离目标也远——解封装器还在朝目标推进，
 *   不应反复重写目标，否则会把正在进行的推进打断重来。
 *
 * 负样本（时钟读取失败）一律当作 [SeekLanding.FLUSHING]，避免无端重试。
 */
internal fun classifySeekLanding(
    firstMs: Long,
    secondMs: Long,
    targetMs: Long,
    toleranceMs: Long,
    advanceMs: Long,
): SeekLanding {
    if (firstMs < 0L || secondMs < 0L || targetMs < 0L) return SeekLanding.FLUSHING
    if (kotlin.math.abs(firstMs - targetMs) <= toleranceMs ||
        kotlin.math.abs(secondMs - targetMs) <= toleranceMs
    ) {
        return SeekLanding.LANDED
    }
    return if (secondMs - firstMs >= advanceMs) SeekLanding.DROPPED else SeekLanding.FLUSHING
}

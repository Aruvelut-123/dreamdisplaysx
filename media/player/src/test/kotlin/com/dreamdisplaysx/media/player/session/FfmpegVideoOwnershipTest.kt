package com.dreamdisplaysx.media.player.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [FfmpegVideoOwnership] 现在的全部职责只有一条：FFmpeg 是唯一的播放后端。
 *
 * 以前这里钉的是"视频/音频/时钟归谁"的拆分编排；libvlc 删除后，`Plan` 恒为 FFmpeg，
 * 这些用例改为钉住这个不变量，防止有人再把它改回按平台分支。
 */
internal class FfmpegVideoOwnershipTest {

    @Test
    fun `every plan hands video audio and clock to ffmpeg`() {
        val plan = FfmpegVideoOwnership.plan(hwAccelEnabled = true, isAndroid = true)

        assertTrue(plan.videoIsFfmpeg, "video must come from the FFmpeg pipeline")
        assertTrue(plan.audioIsFfmpeg, "audio must come from the FFmpeg pipeline")
        assertEquals(FfmpegVideoOwnership.Backend.FFMPEG, plan.clockBackend)
        assertEquals(FfmpegVideoOwnership.Backend.FFMPEG, plan.videoBackend)
        assertEquals(FfmpegVideoOwnership.Backend.FFMPEG, plan.audioBackend)
        assertFalse(plan.isSplit, "there is no second backend to split against any more")
    }

    @Test
    fun `clock is always owned by ffmpeg`() {
        val plan = FfmpegVideoOwnership.plan(hwAccelEnabled = false, isAndroid = false)
        assertEquals(FfmpegVideoOwnership.Backend.FFMPEG, FfmpegVideoOwnership.clockOwner(plan))
    }

    @Test
    fun `android without hardware acceleration is still ffmpeg`() {
        // libvlc 删掉后没有"退回另一个后端"这一说：硬解关闭只会让 FFmpeg 走软件档
        val plan = FfmpegVideoOwnership.plan(hwAccelEnabled = false, isAndroid = true)
        assertTrue(plan.videoIsFfmpeg)
        assertTrue(plan.audioIsFfmpeg)
    }
}

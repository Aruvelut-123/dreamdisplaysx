package com.dreamdisplaysx.media.player.ffmpeg

import com.dreamdisplaysx.api.media.model.FramePixelFormat
import com.dreamdisplaysx.api.media.player.FrameUploader
import com.dreamdisplaysx.api.media.player.GpuTextureRef
import com.dreamdisplaysx.api.media.player.RenderExecutor
import com.dreamdisplaysx.api.media.stream.model.MediaStream
import com.dreamdisplaysx.api.media.stream.model.MediaStreamType
import com.dreamdisplaysx.media.player.pipeline.PlaybackClock
import com.dreamdisplaysx.media.player.stream.ActiveStreams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer

/**
 * [FfmpegSession] 的并行质量切换预热通道在纯 JVM 层的契约。
 *
 * 真正的预热需要解封装与解码（native），单测只钉「没有预热在飞时的门」——这几条
 * 状态查询与门控返回错了，上层 [com.dreamdisplaysx.platform.client.displays.DisplayFrameUploader]
 * 的 handoff 协议就会假阳性地 promote 一个不存在的通道，或者把一个可用的预热误判为已取消。
 *
 * 这些用例用 [FrameUploaderFactory] 的假实现构造一个不碰 native 的会话：
 *  - 新建会话没有预热通道（[hasIncoming] 为 false），[promoteIncoming] 必须返回 false
 *    （「already aborted」语义）；
 *  - 没有预热时 [updateIncomingFrame] 返回 false；
 *  - 没有预热时 [stop] / [cleanup] 不应抛异常。
 */
internal class FfmpegIncomingChannelTest {

    private val noopUploader = object : FrameUploader {
        override fun canUpload(): Boolean = true
        override fun uploadInterleaved(
            target: GpuTextureRef, src: ByteBuffer, format: FramePixelFormat,
        ): Boolean = true

        override fun uploadPlanar(
            y: GpuTextureRef, u: GpuTextureRef, v: GpuTextureRef, src: ByteBuffer,
        ): Boolean = true

        override fun cleanup() = Unit
    }

    private fun newSession(clock: PlaybackClock = PlaybackClock()): FfmpegSession = FfmpegSession(
        debugLabel = "incoming-test",
        clock = clock,
        renderExecutor = RenderExecutor { it() },
        uploaderFactory = { noopUploader },
        useHwAccel = false,
    )

    private val texture = object : GpuTextureRef {}

    @Test
    fun `a fresh session has no incoming channel`() {
        val session = newSession()
        assertFalse(session.hasIncoming(), "no warm-up must mean hasIncoming() == false")
        session.cleanup()
    }

    @Test
    fun `promoteIncoming is false when nothing is warming up`() {
        val session = newSession()
        assertFalse(
            session.promoteIncoming(),
            "promoteIncoming() without a warm channel must report the already-aborted state",
        )
        session.cleanup()
    }

    @Test
    fun `updateIncomingFrame is a no-op returning false without a warm frame`() {
        val session = newSession()
        assertFalse(session.updateIncomingFrame(texture, 640, 360))
        assertFalse(
            session.updateIncomingFramePlanar(texture, texture, texture, 640, 360),
            "the FFmpeg session only produces packed BGRA, planar stays false",
        )
        session.cleanup()
    }

    @Test
    fun `stop and cleanup without a warm-up do not throw`() {
        val session = newSession()
        session.stop()
        assertFalse(session.hasIncoming())
        session.cleanup()
        // 第二遍 cleanup 幂等（released 位）
        session.cleanup()
        assertTrue(true, "reached the end without an exception")
    }

    @Test
    fun `promoting twice keeps reporting false after the session is left idle`() {
        val session = newSession()
        assertFalse(session.promoteIncoming())
        assertFalse(session.promoteIncoming(), "a promote without a warm channel never becomes true")
        session.cleanup()
    }

    @Test
    fun `pauseNow and stopNow on an idle session do not throw`() {
        val session = newSession()
        session.pauseNow()
        assertFalse(session.isPlaying)
        session.stopNow()
        assertFalse(session.isPlaying)
        session.cleanup()
    }

    @Test
    fun `repositionParked updates parked position including zero`() {
        val session = newSession()
        assertTrue(session.suspend(allowExternalProcess = true, retainBuffered = true))
        assertTrue(session.isParked())

        session.repositionParked(40_168_000_000L)
        assertEquals(40_168_000_000L, session.parkedPositionNanos())

        session.repositionParked(0L)
        assertEquals(0L, session.parkedPositionNanos())

        session.cleanup()
    }

    @Test
    fun `beginSeek on a stopped session resets clock and returns false so loop restarts`() {
        val clock = PlaybackClock()
        clock.rebaseTo(45_000_000_000L)
        val session = newSession(clock)
        val dummyVideo = MediaStream(
            url = "https://example.com/video.mp4",
            type = MediaStreamType.VIDEO,
            codec = "h264",
            width = 852,
            height = 480,
            fps = 30.0,
            bitrate = 1_000_000,
            audioTrackName = null,
            audioTrackLang = null,
        )
        val dummyAudio = MediaStream(
            url = "https://example.com/audio.mp4",
            type = MediaStreamType.AUDIO,
            codec = "aac",
            width = null,
            height = null,
            fps = null,
            bitrate = 128_000,
            audioTrackName = null,
            audioTrackLang = null,
        )
        val streams = ActiveStreams(
            availableVideo = listOf(dummyVideo),
            availableAudio = listOf(dummyAudio),
            currentVideo = dummyVideo,
            currentAudio = dummyAudio,
        )

        assertFalse(session.isPlaying)
        assertFalse(
            session.beginSeek(streams, 0L, 480),
            "beginSeek on a stopped/EOS session must return false so MediaPlayer calls startStreams",
        )
        assertEquals(0L, clock.originNanos)
        assertFalse(clock.isRunning)

        session.cleanup()
    }
}

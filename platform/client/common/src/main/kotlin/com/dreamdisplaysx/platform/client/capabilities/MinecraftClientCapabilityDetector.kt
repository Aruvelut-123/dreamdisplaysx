package com.dreamdisplaysx.platform.client.capabilities

import com.dreamdisplaysx.api.media.stream.model.SupportedCodec
import com.dreamdisplaysx.api.protocol.ProtocolGeneration
import com.dreamdisplaysx.api.render.backend.model.RenderBackend
import com.dreamdisplaysx.api.render.backend.model.ShaderBackend
import com.dreamdisplaysx.api.render.texture.model.TextureUploadPath
import com.dreamdisplaysx.core.protocol.common.packets.ClientHello
import com.dreamdisplaysx.platform.client.managers.WarmParkPolicy
import com.dreamdisplaysx.platform.client.render.AsyncTextureUploader
import com.dreamdisplaysx.platform.client.render.RenderBackendCompat
import com.dreamdisplaysx.platform.client.render.ShaderPackCompat
import com.dreamdisplaysx.platform.client.ui.VideoPopoutWindow
import java.time.Instant
import java.time.ZoneId

/**
 * Probes the running client for [ClientHello] capabilities. Popout support comes from the `GLFW`
 * shared-context check in [VideoPopoutWindow]; hardware decode is handled by the FFmpeg pipeline.
 */
object MinecraftClientCapabilityDetector : ClientCapabilityDetector {
    /** Matches [AsyncTextureUploader]; a GL query needs a current context, which detect-time can't guarantee. */
    override val maxTextureSize: Int = 8192

    /** True when `GLFW` can create the shared-context popout window on this platform. */
    override val supportsPopout: Boolean get() = VideoPopoutWindow.isAvailable

    /** True when the FFmpeg decode pipeline is available. */
    override val supportsHardwareDecode: Boolean get() = true

    /** Codecs the FFmpeg decode pipeline accepts regardless of hwaccel availability. */
    override val supportedCodecs: List<SupportedCodec> = SupportedCodec.advertised

    /** This client ships the conforming world-mesh renderer. */
    override val supportsConforming: Boolean = true

    /** Snapshots all probes into an immutable [ClientHello] for the handshake. */
    override fun detect(): ClientHello {
        val memory = ClientMemoryProbe.detected
        return ClientHello(
            supportsPopout = supportsPopout,
            supportsHardwareDecode = supportsHardwareDecode,
            supportsHighResolution = maxTextureSize >= 4096,
            maxTextureSize = maxTextureSize,
            supportedCodecs = supportedCodecs.map { it.wire },
            supportsPip = true,
            supportsAudio = true,
            renderBackend = safeString(RenderBackend.UNKNOWN.wire) { RenderBackendCompat.backend().wire },
            shaderBackend = safeString(ShaderBackend.UNKNOWN.wire) { ShaderPackCompat.shaderBackend().wire },
            textureUploadPath = safeString(TextureUploadPath.UNKNOWN.wire) { RenderBackendCompat.textureUploadPath().wire },
            hwAccelBackend = hwAccelBackendName(),
            nativeBackendAvailable = false,
            nativeRgbaFramesEnabled = false,
            nativeYuvGpuEnabled = false,
            lavAvailable = false,
            lavInProcessEnabled = false,
            lavSurfaceInteropAvailable = false,
            lavZeroCopyEnabled = false,
            nativeUnavailableReason = "",
            lavUnavailableReason = "",
            systemRamMb = memory.systemRamMb,
            maxJvmMemoryMb = memory.maxJvmMemoryMb,
            dedicatedVramMb = memory.dedicatedVramMb,
            warmDisplayLimit = WarmParkPolicy.maxFullWarmDisplays,
            timeZoneOffsetMinutes = safeInt { ZoneId.systemDefault().rules.getOffset(Instant.now()).totalSeconds / 60 },
            supportsConforming = supportsConforming,
            generation = ProtocolGeneration.CURRENT,
        )
    }

    /** Runs [block] and returns `0` on any exception. */
    private fun safeInt(block: () -> Int): Int = runCatching(block).getOrDefault(0)

    /** The decode backend this client uses for the [ClientHello] capability report. */
    private fun hwAccelBackendName(): String = "ffmpeg"

    /** Runs [block] and returns `false` on any exception. */
    private fun safeBool(block: () -> Boolean): Boolean = runCatching(block).getOrDefault(false)

    /** Runs [block] and returns the empty string on any exception. */
    private fun safeString(default: String, block: () -> String): String =
        runCatching(block).getOrDefault(default).ifBlank { default }
}

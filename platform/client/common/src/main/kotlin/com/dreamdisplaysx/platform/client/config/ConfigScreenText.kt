package com.dreamdisplaysx.platform.client.config

import com.dreamdisplaysx.platform.client.utils.literalText
import com.dreamdisplaysx.platform.client.utils.translatableText
import com.dreamdisplaysx.platform.client.utils.translatableWithFallbackCompat
import com.dreamdisplaysx.platform.client.ConfigEntry
import net.minecraft.network.chat.Component

/**
 * Shared localized display text for the configuration screens (Cloth Config).
 *
 * Every label uses `dreamdisplaysx.config.*` translation keys so the same keys work on both
 * platforms; the [decoderLabel] function localizes each FFmpeg backend name when a known key
 * exists (`dreamdisplaysx.config.decoder.<name>`) and falls back to the raw name otherwise.
 */
object ConfigScreenText {

    /** Known decoder values that have a translation key in every language file. */
    private val KNOWN_DECODER_VALUES = setOf(
        "auto", "software", "cuda", "qsv", "amf", "d3d11va", "vaapi",
        "vulkan", "videotoolbox", "dxva2", "mediacodec", "nvdec", "vdpau",
        "drm", "d3d12va", "v4l2m2m", "opencl", "v4l2request", "ohcodec", "v3d",
    )

    /** Field labels / tooltips shared by the config screens. */
    object Keys {
        const val TITLE = "dreamdisplaysx.config.title"
        const val CATEGORY_GENERAL = "dreamdisplaysx.config.category.general"
        const val DISPLAYS_ENABLED = "dreamdisplaysx.config.displays_enabled"
        const val DISPLAYS_ENABLED_TOOLTIP = "dreamdisplaysx.config.displays_enabled.tooltip"
        const val FLASHBACK_RENDER_HUD = "dreamdisplaysx.config.flashback_render_hud"
        const val FLASHBACK_RENDER_HUD_TOOLTIP = "dreamdisplaysx.config.flashback_render_hud.tooltip"
        const val FLASHBACK_RENDER_DISPLAYS = "dreamdisplaysx.config.flashback_render_displays"
        const val FLASHBACK_RENDER_DISPLAYS_TOOLTIP = "dreamdisplaysx.config.flashback_render_displays.tooltip"
        const val PREFER_FPS60 = "dreamdisplaysx.config.prefer_fps60"
        const val PREFER_FPS60_TOOLTIP = "dreamdisplaysx.config.prefer_fps60.tooltip"
        const val USE_HW_ACCEL = "dreamdisplaysx.config.use_hw_accel"
        const val USE_HW_ACCEL_TOOLTIP = "dreamdisplaysx.config.use_hw_accel.tooltip"
        const val DECODER = "dreamdisplaysx.config.decoder"
        const val DECODER_TOOLTIP = "dreamdisplaysx.config.decoder.tooltip"
        const val RESET = "dreamdisplaysx.config.reset"
        const val MUTE_ON_ALT_TAB = "dreamdisplaysx.config.mute_on_alt_tab"
        const val MUTE_ON_ALT_TAB_TOOLTIP = "dreamdisplaysx.config.mute_on_alt_tab.tooltip"
        const val AUDIO_BINAURAL = "dreamdisplaysx.config.audio_binaural"
        const val AUDIO_BINAURAL_TOOLTIP = "dreamdisplaysx.config.audio_binaural.tooltip"
        const val DEFAULT_RENDER_DISTANCE = "dreamdisplaysx.config.default_render_distance"
        const val DEFAULT_RENDER_DISTANCE_TOOLTIP = "dreamdisplaysx.config.default_render_distance.tooltip"
        const val DEFAULT_VOLUME = "dreamdisplaysx.config.default_volume"
        const val DEFAULT_VOLUME_TOOLTIP = "dreamdisplaysx.config.default_volume.tooltip"
        const val AUDIO_ACOUSTICS = "dreamdisplaysx.config.audio_acoustics"
        const val AUDIO_ACOUSTICS_TOOLTIP = "dreamdisplaysx.config.audio_acoustics.tooltip"
        const val CDN_MIRROR = "dreamdisplaysx.config.cdn_mirror"
        const val CDN_MIRROR_TOOLTIP = "dreamdisplaysx.config.cdn_mirror.tooltip"
    }

    /** Uses a declarative entry's English label until a translation or resource-pack override exists. */
    fun entryLabel(entry: ConfigEntry<*>): Component =
        //? if >=1.19.2 {
        Component.translatableWithFallback("dreamdisplaysx.config.${entry.key.replace('-', '_')}", entry.label)
        //?} else
        /*translatableWithFallbackCompat("dreamdisplaysx.config.${entry.key.replace('-', '_')}", entry.label)*/

    /** Keeps new entry tooltips readable without requiring every language file to define the key. */
    fun entryTooltip(entry: ConfigEntry<*>): Component =
        //? if >=1.19.2 {
        Component.translatableWithFallback("dreamdisplaysx.config.${entry.key.replace('-', '_')}.tooltip", entry.comment)
        //?} else
        /*translatableWithFallbackCompat("dreamdisplaysx.config.${entry.key.replace('-', '_')}.tooltip", entry.comment)*/

    /** Localized component for the decoder dropdown label. Falls back to the raw [value] when the key is unknown. */
    fun decoderLabel(value: String): Component =
        if (value in KNOWN_DECODER_VALUES) translatableText("dreamdisplaysx.config.decoder.$value")
        else literalText(value)

    /** Localized component for the Bilibili CDN mirror dropdown label. */
    fun cdnLabel(value: String): Component {
        val label = com.dreamdisplaysx.media.player.cdn.BilibiliCdnMirror.CDN_LABELS[value]
            ?: return literalText(value)
        return translatableText("dreamdisplaysx.config.cdn.$label")
    }
}
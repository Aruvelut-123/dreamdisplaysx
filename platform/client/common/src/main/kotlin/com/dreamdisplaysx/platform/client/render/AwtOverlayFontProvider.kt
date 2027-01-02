package com.dreamdisplaysx.platform.client.render

import com.dreamdisplaysx.util.log.DreamLog
import java.awt.Font
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.font.FontRenderContext
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.io.File
import java.io.FileInputStream
import java.text.AttributedString
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/** AWT-only font loader. Instantiate this backend only after [OverlayTextSupport.available]. */
internal object AwtOverlayFontProvider {
    private val logger = DreamLog.of("AwtOverlayFontProvider")
    private const val CJK_PROBE = '\u4E2D'
    private const val MAX_DERIVED_CACHE = 64

    private data class FontKey(val style: Int, val sizePx: Int)
    private data class LoadedPrimary(val path: String?, val font: Font)

    private val primaryDerivedCache = ConcurrentHashMap<FontKey, Font>()
    private val secondaryDerivedCache = ConcurrentHashMap<FontKey, List<Font>>()
    private val registeredDerivedCache = ConcurrentHashMap<FontKey, List<Font>>()

    /** One code-point-safe font run used by the shared measurement and drawing layout. */
    internal data class FontRun(val start: Int, val endExclusive: Int, val font: Font)

    /** Shared shaped text layout; the same object can be measured and drawn with matching metrics. */
    internal class OverlayLayout internal constructor(private val delegate: TextLayout) {
        val advance: Float
            get() = delegate.advance
        val ascent: Float
            get() = delegate.ascent
        val lineHeight: Int
            get() = ceil((delegate.ascent + delegate.descent + delegate.leading).toDouble())
                .toInt()
                .coerceAtLeast(1)

        fun draw(graphics: Graphics2D, x: Float, baseline: Float) {
            delegate.draw(graphics, x, baseline)
        }
    }

    /**
     * Strips variation selectors and zero-width format characters that OpenJDK AWT renders as
     * stray tofu boxes (`口`) beside otherwise supported symbols (e.g. `❤️` -> `❤口`).
     * Returns [text] unchanged when no such code points are present or stripping would leave it empty.
     */
    internal fun sanitizeForRendering(text: String): String {
        var needsStrip = false
        var scan = 0
        while (scan < text.length) {
            val cp = text.codePointAt(scan)
            if (isIgnorableOverlayCodePoint(cp)) {
                needsStrip = true
                break
            }
            scan += Character.charCount(cp)
        }
        if (!needsStrip) return text

        val sb = StringBuilder(text.length)
        var offset = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            if (!isIgnorableOverlayCodePoint(cp)) sb.appendCodePoint(cp)
            offset += Character.charCount(cp)
        }
        return if (sb.isEmpty()) text else sb.toString()
    }

    private fun isIgnorableOverlayCodePoint(cp: Int): Boolean =
        cp == 0xFE0E ||
            cp == 0xFE0F ||
            cp == 0x200B ||
            cp == 0x2060 ||
            cp == 0xFEFF ||
            cp in 0xE0100..0xE01EF

    /**
     * Selects the logical composite for text it can display. A physical fallback face is returned
     * only when the whole string is one fallback run; mixed strings are shaped through [layout].
     */
    fun fontFor(text: String, style: Int, sizePx: Int): Font {
        val logical = logicalFont(style, sizePx)
        val runs = fontRuns(text, logical)
        return if (runs.size == 1) runs[0].font else logical
    }

    /** Builds Unicode-safe runs while preserving the logical composite wherever it has coverage. */
    internal fun fontRuns(text: String, style: Int, sizePx: Int): List<FontRun> =
        fontRuns(text, logicalFont(style, sizePx))

    /** Package-visible overload keeping single-fallback selection deterministic in JVM tests. */
    internal fun fontRuns(text: String, logical: Font, cjk: Font? = null): List<FontRun> {
        if (text.isEmpty()) return emptyList()
        if (logical.canDisplayUpTo(text) == -1) {
            return listOf(FontRun(0, text.length, logical))
        }
        if (cjk != null) {
            return fontRuns(text, logical, listOf(cjk))
        }

        val key = FontKey(logical.style, logical.size.coerceAtLeast(1))
        val primary = derivedPrimaryCjk(key)
        val fallbacks = ArrayList<Font>(1)
        fallbacks += primary
        if (hasUncoveredCodePoint(text, logical, fallbacks)) {
            fallbacks.addAll(derivedSecondaryFallbacks(key))
        }
        if (hasUncoveredCodePoint(text, logical, fallbacks)) {
            fallbacks.addAll(derivedRegisteredFallbacks(key))
        }
        return fontRuns(text, logical, fallbacks)
    }

    /**
     * Builds Unicode-safe font runs across [logical] and ordered [fallbacks].
     *
     * Any code point missing from [logical] — including fullwidth punctuation, ellipsis, kaomoji
     * characters, math symbols, arrows, and rare CJK glyphs — is routed to the first fallback font
     * that actually carries the glyph instead of gating fallback behind an `isCjk()` check.
     */
    internal fun fontRuns(text: String, logical: Font, fallbacks: List<Font>): List<FontRun> {
        if (text.isEmpty()) return emptyList()
        if (logical.canDisplayUpTo(text) == -1) {
            return listOf(FontRun(0, text.length, logical))
        }

        val runs = ArrayList<FontRun>()
        var start = 0
        var selected: Font? = null
        var offset = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            val next = offset + Character.charCount(codePoint)
            val font = when {
                logical.canDisplay(codePoint) -> logical
                else -> fallbacks.firstOrNull { it.canDisplay(codePoint) } ?: logical
            }
            if (selected == null) {
                selected = font
                start = offset
            } else if (selected != font) {
                runs += FontRun(start, offset, selected)
                start = offset
                selected = font
            }
            offset = next
        }
        selected?.let { runs += FontRun(start, text.length, it) }
        return runs
    }

    private fun hasUncoveredCodePoint(text: String, logical: Font, fallbacks: List<Font>): Boolean {
        var offset = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            if (!logical.canDisplay(cp) && fallbacks.none { it.canDisplay(cp) }) return true
            offset += Character.charCount(cp)
        }
        return false
    }

    /** Creates a shaped layout whose metrics and drawing use exactly the same sanitized font runs. */
    internal fun layout(text: String, style: Int, sizePx: Int, frc: FontRenderContext): OverlayLayout {
        require(text.isNotEmpty()) { "Text layout cannot be empty" }
        val sanitized = sanitizeForRendering(text)
        val logical = logicalFont(style, sizePx)
        val runs = fontRuns(sanitized, logical)
        val attributed = AttributedString(sanitized)
        for (run in runs) {
            attributed.addAttribute(TextAttribute.FONT, run.font, run.start, run.endExclusive)
        }
        return OverlayLayout(TextLayout(attributed.getIterator(), frc))
    }

    private fun logicalFont(style: Int, sizePx: Int): Font =
        Font(Font.SANS_SERIF, style, sizePx.coerceAtLeast(1)).deriveFont(
            style,
            sizePx.coerceAtLeast(1).toFloat(),
        )

    private fun derivedPrimaryCjk(key: FontKey): Font {
        if (primaryDerivedCache.size > MAX_DERIVED_CACHE) primaryDerivedCache.clear()
        return primaryDerivedCache.getOrPut(key) {
            primaryCjk.font.deriveFont(key.style, key.sizePx.toFloat())
        }
    }

    private fun derivedSecondaryFallbacks(key: FontKey): List<Font> {
        if (secondaryDerivedCache.size > MAX_DERIVED_CACHE) secondaryDerivedCache.clear()
        return secondaryDerivedCache.getOrPut(key) {
            secondarySystemFonts.map { it.deriveFont(key.style, key.sizePx.toFloat()) }
        }
    }

    private fun derivedRegisteredFallbacks(key: FontKey): List<Font> {
        if (registeredDerivedCache.size > MAX_DERIVED_CACHE) registeredDerivedCache.clear()
        return registeredDerivedCache.getOrPut(key) {
            registeredVectorFonts.map { it.deriveFont(key.style, key.sizePx.toFloat()) }
        }
    }

    private val primaryCjk: LoadedPrimary by lazy {
        try {
            loadCjkFont()
        } catch (error: Exception) {
            OverlayTextSupport.reportFailure("CJK font initialization", error)
            LoadedPrimary(null, Font(Font.SANS_SERIF, Font.PLAIN, 12))
        } catch (error: LinkageError) {
            OverlayTextSupport.reportFailure("CJK font initialization", error)
            LoadedPrimary(null, Font(Font.SANS_SERIF, Font.PLAIN, 12))
        }
    }

    private val secondarySystemFonts: List<Font> by lazy {
        try {
            loadSecondarySystemFonts(primaryCjk.path)
        } catch (error: Exception) {
            OverlayTextSupport.reportFailure("secondary system font initialization", error)
            emptyList()
        } catch (error: LinkageError) {
            OverlayTextSupport.reportFailure("secondary system font initialization", error)
            emptyList()
        }
    }

    private val registeredVectorFonts: List<Font> by lazy {
        try {
            GraphicsEnvironment.getLocalGraphicsEnvironment().allFonts
                .filterNot { isBitmapEmojiFont(it) }
                .distinctBy { it.fontName }
        } catch (error: Exception) {
            OverlayTextSupport.reportFailure("registered fallback font lookup", error)
            emptyList()
        } catch (error: LinkageError) {
            OverlayTextSupport.reportFailure("registered fallback font lookup", error)
            emptyList()
        }
    }

    private fun isBitmapEmojiFont(font: Font): Boolean =
        font.fontName.contains("ColorEmoji", ignoreCase = true) ||
            font.family.contains("ColorEmoji", ignoreCase = true)

    private fun loadCjkFont(): LoadedPrimary {
        val candidates = linkedSetOf<String>()
        System.getProperty("dreamdisplaysx.fontFile")?.trim()?.takeIf { it.isNotEmpty() }?.let(candidates::add)
        candidates += listOf(
            "/system/fonts/NotoSansCJK-Regular.ttc",
            "/system/fonts/NotoSansCJK-Bold.ttc",
            "/system/fonts/NotoSansCJKsc-Regular.otf",
            "/system/fonts/NotoSansSC-Regular.otf",
            "/system/fonts/NotoSansCJK-Regular.otf",
            "/system/fonts/NotoSansCJK-VF.ttf",
            "/system/fonts/NotoSansCJKsc-VF.ttf",
            "/system/fonts/MiSans-Regular.ttf",
            "/system/fonts/MiSansVF.ttf",
            "/system/fonts/HarmonyOS_Sans_SC_Regular.ttf",
            "/system/fonts/OPPO-Sans-Regular.ttf",
            "/system/fonts/SysSans-Hans-Regular.ttf",
            "/system/fonts/DroidSansFallback.ttf",
            "/system/fonts/SourceHanSansCN-Regular.otf",
            "/system_ext/fonts/NotoSansCJK-Regular.ttc",
            "/product/fonts/NotoSansCJK-Regular.ttc",
            "/data/fonts/NotoSansCJK-Regular.ttc",
        )
        val javaHome = System.getProperty("java.home")?.takeIf { it.isNotBlank() }
        if (javaHome != null) {
            candidates += "$javaHome/lib/fonts/NotoSansCJK-Regular.ttc"
            candidates += "$javaHome/lib/fonts/NotoSansSC-Regular.otf"
            candidates += "$javaHome/lib/fonts/DroidSansFallback.ttf"
        }

        for (path in candidates) {
            loadCjkFontFile(File(path))?.let { font ->
                logger.info("Using CJK overlay font {}.", path)
                return LoadedPrimary(path, font)
            }
        }

        try {
            GraphicsEnvironment.getLocalGraphicsEnvironment().allFonts
                .firstOrNull { !isBitmapEmojiFont(it) && it.canDisplay(CJK_PROBE) }
        } catch (error: Exception) {
            OverlayTextSupport.reportFailure("registered CJK font lookup", error)
            null
        } catch (error: LinkageError) {
            OverlayTextSupport.reportFailure("registered CJK font lookup", error)
            null
        }?.let { font ->
            logger.info("Using registered CJK overlay font {}.", font.family)
            return LoadedPrimary(null, font)
        }

        logger.warn("No CJK-capable overlay font found; keeping the logical SansSerif composite.")
        return LoadedPrimary(null, Font(Font.SANS_SERIF, Font.PLAIN, 12))
    }

    private fun loadSecondarySystemFonts(primaryPath: String?): List<Font> {
        val loaded = ArrayList<Font>()
        for (path in SECONDARY_SYSTEM_FONT_PATHS) {
            if (path == primaryPath) continue
            if (path.contains("ColorEmoji", ignoreCase = true)) continue
            val file = File(path)
            if (!file.isFile || !file.canRead()) continue
            loadAnyFaces(file).forEach { face ->
                if (!isBitmapEmojiFont(face)) loaded += face
            }
        }
        if (loaded.isNotEmpty()) {
            logger.info("Loaded {} secondary overlay fallback font face(s).", loaded.size)
        }
        return loaded
    }

    private fun loadCjkFontFile(file: File): Font? {
        val faces = loadAnyFaces(file).filter { it.canDisplay(CJK_PROBE) && !isBitmapEmojiFont(it) }
        if (faces.isEmpty()) return null
        return faces.firstOrNull { face ->
            val label = "${face.fontName} ${face.name} ${face.psName}"
            label.contains("SC", ignoreCase = true) ||
                label.contains("Hans", ignoreCase = true) ||
                label.contains("CN", ignoreCase = true)
        } ?: faces.first()
    }

    private fun loadAnyFaces(file: File): Array<Font> {
        if (!file.isFile || !file.canRead()) return emptyArray()
        return try {
            FileInputStream(file).use { input ->
                Font.createFonts(input)
            }
        } catch (error: Exception) {
            OverlayTextSupport.reportFailure("font file ${file.path}", error)
            emptyArray()
        } catch (error: LinkageError) {
            OverlayTextSupport.reportFailure("font file ${file.path}", error)
            emptyArray()
        }
    }

    private val SECONDARY_SYSTEM_FONT_PATHS = listOf(
        "/system/fonts/NotoSansSymbols-Regular-Subsetted.ttf",
        "/system/fonts/NotoSansSymbols-Regular-Subsetted2.ttf",
        "/system/fonts/NotoSansSymbols2-Regular.ttf",
        "/system/fonts/NotoSansMath-Regular.ttf",
        "/system/fonts/Roboto-Regular.ttf",
        "/system/fonts/RobotoStatic-Regular.ttf",
        "/system/fonts/DroidSansFallback.ttf",
        "/system/fonts/NotoSerifCJK-Regular.ttc",
        "/system/fonts/NotoSansArabic-Regular.ttf",
        "/system/fonts/NotoSansDevanagari-Regular.ttf",
        "/system/fonts/NotoSansHebrew-Regular.ttf",
        "/system/fonts/NotoSansThai-Regular.ttf",
    )
}

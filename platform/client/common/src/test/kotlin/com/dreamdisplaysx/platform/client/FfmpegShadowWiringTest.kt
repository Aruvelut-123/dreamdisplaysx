package com.dreamdisplaysx.platform.client

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Guards against shipping a client loader jar without JavaCPP / FFmpeg bindings.
 *
 * `:media:player` declares `api(libs.javacpp)` and `api(libs.ffmpeg)`, but each
 * loader's `shadowJar` task filters inclusions through `dreamDisplaysShadedDependencies`
 * and its own `shadow(...)` dependencies. When `javacpp`/`ffmpeg` are missing from
 * either side, the build succeeds yet `FfmpegNatives.install()` fails at runtime with
 * `NoClassDefFoundError: org/bytedeco/javacpp/Loader`.
 */
class FfmpegShadowWiringTest {
    @Test
    fun `shared shadow allow-list includes javacpp and ffmpeg without relocating org_bytedeco`() {
        val shadowFile = File(repoRoot(), "gradle/src/main/kotlin/support/shadow/DreamDisplaysXShadow.kt")
        assertTrue(shadowFile.isFile, "DreamDisplaysXShadow.kt is missing")
        val text = shadowFile.readText()

        val depsBlock = extractListBody(text, "dreamDisplaysShadedDependencies")
        assertTrue(
            depsBlock.contains("\"org.bytedeco:javacpp\""),
            "dreamDisplaysShadedDependencies must include org.bytedeco:javacpp",
        )
        assertTrue(
            depsBlock.contains("\"org.bytedeco:ffmpeg\""),
            "dreamDisplaysShadedDependencies must include org.bytedeco:ffmpeg",
        )

        val relocateBlock = extractListBody(text, "dreamDisplaysShadedPackages")
        assertFalse(
            relocateBlock.contains("\"org.bytedeco"),
            "org.bytedeco must NOT be relocated (native JNI symbols bind to org.bytedeco.*)",
        )
    }

    @Test
    fun `every client loader bundles javacpp and ffmpeg`() {
        for (loader in listOf("fabric", "neoforge", "forge")) {
            val buildFile = File(repoRoot(), "platform/client/$loader/build.gradle.kts")
            assertTrue(buildFile.isFile, "missing $loader build script")
            val text = buildFile.readText()
            assertTrue(
                text.contains("shadow(libs.javacpp)") && text.contains("shadow(libs.ffmpeg)"),
                "platform/client/$loader/build.gradle.kts must declare shadow(libs.javacpp) and shadow(libs.ffmpeg)",
            )
            if (loader == "neoforge" || loader == "forge") {
                assertTrue(
                    text.contains("vendoredLibraries(libs.javacpp)") && text.contains("vendoredLibraries(libs.ffmpeg)"),
                    "platform/client/$loader/build.gradle.kts must declare vendoredLibraries(libs.javacpp) and vendoredLibraries(libs.ffmpeg)",
                )
            }
        }
    }

    @Test
    fun `every client loader bundles the non-Windows JavaCPP JNI shims`() {
        val shadowFile = File(repoRoot(), "gradle/src/main/kotlin/support/shadow/DreamDisplaysXShadow.kt")
        assertTrue(shadowFile.isFile, "DreamDisplaysXShadow.kt is missing")
        val shadowText = shadowFile.readText()
        val platforms = extractListBody(shadowText, "dreamDisplaysBundledJniShimPlatforms")
        for (platform in listOf(
            "linux-x86_64", "linux-arm64", "macosx-x86_64", "macosx-arm64", "android-arm64", "android-x86_64",
        )) {
            assertTrue(
                platforms.contains("\"$platform\""),
                "dreamDisplaysBundledJniShimPlatforms must include $platform",
            )
        }
        assertTrue(
            shadowText.contains("abstract class ExtractFfmpegJniShims") &&
                shadowText.contains("startsWith(\"libjni\")"),
            "ExtractFfmpegJniShims must extract only libjni* entries from the classifier jars",
        )
        assertFalse(
            shadowText.contains("zipTree("),
            "shim extraction must not call Project.zipTree at execution time (configuration cache)",
        )

        for (loader in listOf("fabric", "neoforge", "forge")) {
            val buildFile = File(repoRoot(), "platform/client/$loader/build.gradle.kts")
            assertTrue(buildFile.isFile, "missing $loader build script")
            val text = buildFile.readText()
            assertTrue(
                text.contains("configurations.create(\"ffmpegJniShims\")") &&
                    text.contains("tasks.register<ExtractFfmpegJniShims>(\"unpackFfmpegJniShims\")") &&
                    text.contains("from(unpackFfmpegJniShims)"),
                "platform/client/$loader/build.gradle.kts must bundle the JavaCPP JNI shims into shadowJar",
            )
            assertTrue(
                text.contains("dreamDisplaysBundledJniShimPlatforms.forEach"),
                "platform/client/$loader/build.gradle.kts must resolve the shim classifiers",
            )
        }
    }

    private fun extractListBody(source: String, propertyName: String): String {
        val marker = "val $propertyName = listOf("
        val start = source.indexOf(marker)
        assertTrue(start >= 0, "could not find $marker")
        val end = source.indexOf("\n)", start)
        assertTrue(end > start, "unterminated list for $propertyName")
        return source.substring(start + marker.length, end)
    }

    private fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "platform").isDirectory) return dir
            dir = dir.parentFile
        }
        error("Could not locate the repository root from ${File("").absolutePath}")
    }
}

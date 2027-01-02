package com.dreamdisplaysx.platform.client

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Guards the Forge Maven mirror fallback, repository content scoping, legacy NFRT tool seeding,
 * and nested Paper build isolation so outages on `maven.minecraftforge.net` cannot stall
 * Fabric, Paper, or legacy Forge CI builds.
 */
class ForgeMirrorWiringTest {
    @Test
    fun `settings orders Fabric before Forge, mirrors Forge via CreeperHost, and gates Forge inclusion`() {
        val text = File(repoRoot(), "settings.gradle.kts").readText()

        val fabricIdx = text.indexOf("https://maven.fabricmc.net/")
        val mirrorIdx = text.indexOf("https://maven.creeperhost.net/")
        val forgeIdx = text.indexOf("https://maven.minecraftforge.net/")
        assertTrue(fabricIdx >= 0, "settings.gradle.kts must declare maven.fabricmc.net")
        assertTrue(mirrorIdx >= 0, "settings.gradle.kts must declare maven.creeperhost.net")
        assertTrue(forgeIdx >= 0, "settings.gradle.kts must declare maven.minecraftforge.net")
        assertTrue(fabricIdx < forgeIdx, "maven.fabricmc.net must appear before maven.minecraftforge.net")
        assertTrue(mirrorIdx < forgeIdx, "maven.creeperhost.net must appear before maven.minecraftforge.net")

        val mirrorBlock = text.substring(mirrorIdx, forgeIdx)
        val forgeBlock = text.substring(forgeIdx, text.indexOf("resolutionStrategy", forgeIdx))
        assertTrue(mirrorBlock.contains("content {"), "MinecraftForgeMirror must restrict resolved groups via content { }")
        assertTrue(forgeBlock.contains("content {"), "MinecraftForge must restrict resolved groups via content { }")

        assertTrue(
            text.contains("dreamdisplaysx.skipForge") && text.contains("include(\":platform:client:forge\")"),
            "settings.gradle.kts must gate :platform:client:forge inclusion behind dreamdisplaysx.skipForge",
        )
    }

    @Test
    fun `root build script inserts CreeperHost mirror ahead of Forge Maven with null-safe host check`() {
        val text = File(repoRoot(), "build.gradle.kts").readText()

        assertTrue(text.contains("url.host?.equals(\"maven.minecraftforge.net\""), "build.gradle.kts must null-safely check maven.minecraftforge.net host")
        assertTrue(text.contains("url.host?.equals(\"maven.creeperhost.net\""), "build.gradle.kts must null-safely check maven.creeperhost.net host")
        assertTrue(text.contains("setUrl(\"https://maven.creeperhost.net/\")"), "build.gradle.kts must register CreeperHost Forge mirror")
        assertTrue(text.contains("repositories.add(insertAt, forgeMirror)"), "build.gradle.kts must insert mirror immediately before Forge Maven")
        assertTrue(text.contains("repo.content {"), "build.gradle.kts must scope maven.minecraftforge.net via content { }")
    }

    @Test
    fun `legacy Forge and common scripts drop duplicate Forge Maven and seed NFRT external tools`() {
        val forgeText = File(repoRoot(), "platform/client/forge/build.gradle.kts").readText()
        assertFalse(
            forgeText.contains("maven(\"https://maven.minecraftforge.net/\")"),
            "platform/client/forge/build.gradle.kts must not declare an unfiltered duplicate Forge Maven repository",
        )

        val expectedCoords = listOf(
            "net.minecraftforge:installertools:1.2.0:fatjar@jar",
            "net.minecraftforge:installertools:1.2.10:fatjar@jar",
            "net.minecraftforge:installertools:1.3.0:fatjar@jar",
            "net.minecraftforge:installertools:1.3.2:fatjar@jar",
            "net.minecraftforge:mergetool:1.1.3:fatjar@jar",
            "net.minecraftforge:mergetool:1.1.5:fatjar@jar",
            "net.minecraftforge:ForgeAutoRenamingTool:0.1.17:all@jar",
            "net.minecraftforge:ForgeAutoRenamingTool:0.1.22:all@jar",
            "net.minecraftforge:ForgeAutoRenamingTool:1.0.2:all@jar",
        )

        for (relPath in listOf(
            "platform/client/forge/build.gradle.kts",
            "platform/client/common/build.gradle.kts",
        )) {
            val text = File(repoRoot(), relPath).readText()
            assertTrue(text.contains("legacyNfrtExternalTool"), "$relPath must create per-tool legacyNfrtExternalTool configurations")
            assertTrue(
                text.contains("NeoFormRuntimeTask") && text.contains("addArtifactsToManifest"),
                "$relPath must seed NeoFormRuntimeTask artifact manifests",
            )
            assertTrue(text.contains("isTransitive = false"), "$relPath must keep NFRT tool configurations non-transitive")
            for (coord in expectedCoords) {
                assertTrue(text.contains("\"$coord\""), "$relPath must seed $coord")
            }
        }
    }

    @Test
    fun `nested Paper builds disable daemons, stream output, and skip Forge for 1_20_1`() {
        val text = File(repoRoot(), "platform/server/build.gradle.kts").readText()

        assertTrue(text.contains("\"--no-daemon\""), "nested Gradle builds must pass --no-daemon")
        assertTrue(text.contains("\"-Ddreamdisplaysx.skipForge=true\""), "buildLegacyPaper must pass -Ddreamdisplaysx.skipForge=true")
        assertTrue(text.contains("redirectErrorStream(true)"), "nested Gradle builds must merge stderr and stream output")
        assertTrue(text.contains("taskLogger.lifecycle"), "nested Gradle builds must log child output through the task logger")
        assertFalse(text.contains("ProcessBuilder.Redirect.INHERIT"), "nested Gradle builds must not swallow output via Redirect.INHERIT")
        assertTrue(text.contains("gradlew.bat"), "buildLegacyPaper must handle Windows gradlew.bat")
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

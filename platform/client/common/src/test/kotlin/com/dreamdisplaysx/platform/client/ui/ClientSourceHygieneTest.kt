package com.dreamdisplaysx.platform.client.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Guards two regressions that both looked like "the command does nothing" to a player.
 *
 * 1. `§` was committed to `Client.kt` as the look-alike Han character `\u6402` (U+6402), so every chat
 *    colour code silently rendered as a literal `\u6402`. `Component.literal` does not translate them,
 *    but nothing detected the wrong codepoint either — it compiled and shipped.
 * 2. `/dlogin` opened the login screen synchronously from inside the command handler, which closes
 *    any screen it just opened, so the command appeared to be a no-op. `Minecraft.execute` did not
 *    help: on the render thread it runs the task immediately. Only a queued open drained by the
 *    client tick (Initializer.openScreenNextTick) survives the dispatch.
 *
 * These are source-level assertions on purpose: both bugs are invisible to a compiler and to any
 * runtime test that never opens the real GUI.
 */
class ClientSourceHygieneTest {
    @Test
    fun `client sources use the real section sign, not its look-alikes`() {
        val offenders = mutableListOf<String>()
        for (dir in CLIENT_SOURCE_ROOTS) {
            val root = File(repoRoot(), dir)
            if (!root.isDirectory) continue
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val text = file.readText()
                    LOOK_ALIKE_SECTION_SIGNS.forEach { (wrong, why) ->
                        if (text.contains(wrong)) offenders += "${file.relativeTo(repoRoot())}: $why"
                    }
                }
        }
        assertTrue(offenders.isEmpty(), "Chat colour codes must use '§' (U+00A7):\n" + offenders.joinToString("\n"))
    }

    @Test
    fun `the login screen is queued for a later tick, never opened inside the command handler`() {
        for (file in listOf(
            "platform/client/fabric/src/main/kotlin/com/dreamdisplaysx/platform/client/Client.kt",
            "platform/client/neoforge/src/main/kotlin/com/dreamdisplaysx/platform/client/Client.kt",
            "platform/client/forge/src/main/kotlin/com/dreamdisplaysx/platform/client/Client.kt",
        )) {
            val path = File(repoRoot(), file)
            // Every listed loader's Client.kt is checked unconditionally. The earlier version of
            // this test skipped any file without "PlatformLoginScreen()", which silently excused
            // Forge: its client registered no commands at all, so /dlogin and /dlogoff answered
            // "unknown or incomplete command" on 1.19.4-1.20.1 Forge for months while this test
            // stayed green. A loader client that cannot open the login screen is a bug, not a skip.
            assertTrue(path.isFile, "$file is missing.")
            val text = path.readText()
            assertTrue(
                text.contains("PlatformLoginScreen()"),
                "$file never references PlatformLoginScreen(), so it registers no /dlogin command. " +
                    "Every loader client needs its own client-command registration for that.",
            )

            // `Minecraft.execute` is NOT a deferral: it runs the task immediately when the caller
            // already is on the render thread, which is exactly where a command handler runs. So
            // the screen still opened (and closed) inside the same dispatch. Only a real queued
            // open, drained by the client tick, survives that.
            assertTrue(
                text.contains("openScreenNextTick(PlatformLoginScreen())"),
                "$file must queue PlatformLoginScreen via Initializer.openScreenNextTick; " +
                    "opening it inline (or via Minecraft.execute, which is synchronous on the " +
                    "render thread) is closed again by the command dispatch itself.",
            )
            assertTrue(
                !text.contains(".setScreen(PlatformLoginScreen())") &&
                    !text.contains(".setScreenAndShow(PlatformLoginScreen())") &&
                    !text.contains("execute { MinecraftScreenUtil.setScreen(mc, PlatformLoginScreen()) }"),
                "$file still opens PlatformLoginScreen synchronously.",
            )
        }
    }

    @Test
    fun `the queued login screen is drained by the client tick`() {
        val path = File(
            repoRoot(),
            "platform/client/common/src/main/kotlin/com/dreamdisplaysx/platform/client/Initializer.kt",
        )
        assertTrue(path.isFile, "Initializer.kt is missing.")
        val text = path.readText()
        assertTrue(
            text.contains("private var pendingScreen: Screen? = null"),
            "Initializer must keep the queued screen in pendingScreen.",
        )
        assertTrue(
            text.contains("fun openScreenNextTick(screen: Screen)"),
            "Initializer must expose openScreenNextTick(screen).",
        )
        val tickAt = text.indexOf("fun onEndTick(minecraft: Minecraft)")
        assertTrue(tickAt >= 0, "Initializer.onEndTick is missing.")
        val drainAt = text.indexOf("pendingScreen?.let", tickAt)
        assertTrue(
            drainAt > tickAt,
            "onEndTick must drain pendingScreen, otherwise the queued screen never opens.",
        )
    }

    /** Walks up from the working directory until the Gradle + source layout root is found. */
    private fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "platform").isDirectory) return dir
            dir = dir.parentFile
        }
        error("Could not locate the repository root from ${File("").absolutePath}.")
    }

    private companion object {
        /** Client modules that ship player-visible strings. */
        val CLIENT_SOURCE_ROOTS = listOf(
            "platform/client/common/src/main/kotlin",
            "platform/client/fabric/src/main/kotlin",
            "platform/client/neoforge/src/main/kotlin",
            "platform/client/forge/src/main/kotlin",
        )

        /** Characters that were mistakenly committed in place of U+00A7 SECTION SIGN. */
        val LOOK_ALIKE_SECTION_SIGNS = mapOf(
            "\u6402" to "U+6402 (a Han look-alike) was typed where U+00A7 was meant",
        )
    }
}

package support.shadow

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.DefaultTask
import org.gradle.api.file.CopySpec
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.util.zip.ZipFile

val dreamDisplaysSharedModules = listOf(
    ":platform:client:common",
    ":core",
    ":api",
    ":util",
    ":media:runtime",
    ":media:source",
    ":media:player",
    ":media:audio",
)

val dreamDisplaysShadedDependencies = listOf(
    "org.jetbrains.kotlinx:kotlinx-serialization-core",
    "org.jetbrains.kotlinx:kotlinx-serialization-core-jvm",
    "org.jetbrains.kotlinx:kotlinx-serialization-protobuf",
    "org.jetbrains.kotlinx:kotlinx-serialization-protobuf-jvm",
    "org.jetbrains.kotlinx:kotlinx-serialization-json",
    "org.jetbrains.kotlinx:kotlinx-serialization-json-jvm",
    "org.jetbrains.kotlinx:kotlinx-coroutines-core",
    "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm",
    "org.jetbrains.kotlinx:kotlinx-datetime-jvm",
    "org.xerial:sqlite-jdbc",
    "org.apache.commons:commons-compress",
    "org.tukaani:xz",
    "org.jetbrains.kotlin:kotlin-stdlib",
    "org.jetbrains:annotations",
    "org.tomlj:tomlj",
    "org.antlr:antlr4-runtime",
    "org.semver4j:semver4j",
    "com.github.ben-manes.caffeine:caffeine",
    "com.squareup.okhttp3:okhttp",
    "com.squareup.okhttp3:okhttp-jvm",
    "com.squareup.okio:okio",
    "com.squareup.okio:okio-jvm",
    "org.jetbrains.exposed:exposed-core",
    "org.jetbrains.exposed:exposed-jdbc",
    "org.jetbrains.exposed:exposed-migration-core",
    "org.jetbrains.exposed:exposed-migration-jdbc",
    "com.zaxxer:HikariCP",
    "com.google.protobuf:protobuf-javalite",
    "com.google.zxing:core",
    "org.bytedeco:javacpp",
    "org.bytedeco:ffmpeg",
)

/** Packages relocated under `com.dreamdisplaysx.libs` in every fat loader jar.
 *  `org.bytedeco` (javacpp / ffmpeg) is intentionally NOT relocated: the downloaded
 *  FFmpeg JNI shims bind directly to `Java_org_bytedeco_*` symbols and `FfmpegNatives`
 *  reflects into `org.bytedeco.javacpp.Loader` in the unnamed module. */
val dreamDisplaysShadedPackages = listOf(
    "org.apache.commons.compress",
    "org.tukaani.xz",
    "kotlin",
    "kotlinx",
    // `kotlinx-coroutines-core-jvm` ships `_COROUTINE/` as a *top-level* package, not under
    // `kotlinx/`, so relocating "kotlinx" alone leaves it untouched and it then collides with the
    // same package in KotlinForForge ("Modules dreamdisplaysx and thedarkcolour.kotlinforforge
    // export package _COROUTINE to module ..."), which the JPMS module layer refuses at launch.
    // Shadow matches a relocate by exact package path, so this needs its own entry.
    "_COROUTINE",
    "org.jetbrains.annotations",
    "org.intellij.lang.annotations",
    "org.tomlj",
    "org.antlr",
    "org.semver4j",
    "com.github.benmanes.caffeine",
    "okhttp3",
    "okio",
    "org.jetbrains.exposed",
    "com.zaxxer.hikari",
    "org.jsoup",
    "com.google.protobuf",
    "org.mozilla.javascript",
    "org.mozilla.classfile",
    "com.google.zxing",
)

/** Excludes sqlite-jdbc's native binaries for platforms this project never runs on. */
val dreamDisplaysSqliteNativeExcludes = listOf(
    "org/sqlite/native/Linux-Android/**",
    "org/sqlite/native/Linux-Musl/x86/**",
    "org/sqlite/native/FreeBSD/**",
    "org/sqlite/native/Linux/ppc64/**",
    "org/sqlite/native/Linux/riscv64/**",
    "org/sqlite/native/Linux/arm/**",
    "org/sqlite/native/Linux/armv6/**",
    "org/sqlite/native/Linux/armv7/**",
    "org/sqlite/native/Linux/x86/**",
    "org/sqlite/native/Windows/x86/**",
    "org/sqlite/native/Windows/armv7/**",
    "org/sqlite/native/Windows/aarch64/**",
)

/**
 * Platforms whose JavaCPP JNI shims are bundled inside the client mod jars.
 *
 * Windows FFmpeg archives already carry their JNI DLLs (built by
 * `native/ffmpeg/build.sh`); the Linux/macOS/Android archives built there only
 * contain the FFmpeg shared libraries. The names below are bytedeco's platform
 * classifier names (e.g. `linux-arm64`, not the runtime's `aarch64` spelling).
 */
val dreamDisplaysBundledJniShimPlatforms = listOf(
    "linux-x86_64",
    "linux-arm64",
    "macosx-x86_64",
    "macosx-arm64",
    "android-arm64",
    "android-x86_64",
)

/**
 * Extracts the `libjni*` JavaCPP JNI shims from the bytedeco classifier jars
 * [archives] into [outputDirectory], keeping the jars' original resource paths
 * (desktop: `org/bytedeco/{ffmpeg,javacpp}/<platform>/`, Android:
 * `lib/<abi>/`). Only the JNI wrappers are kept; the FFmpeg shared libraries
 * still come from the downloaded runtime archive.
 *
 * Uses plain `java.util.zip` instead of `Project.zipTree`: touching the
 * project from task execution breaks Gradle's configuration cache.
 */
abstract class ExtractFfmpegJniShims : DefaultTask() {
    @get:InputFiles
    abstract val archives: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun extract() {
        val dest = outputDirectory.get().asFile
        dest.deleteRecursively()
        dest.mkdirs()
        archives.files.forEach { archive ->
            ZipFile(archive).use { zip ->
                for (entry in zip.entries()) {
                    val name = entry.name
                    if (!entry.isDirectory && name.substringAfterLast('/').startsWith("libjni")) {
                        val out = File(dest, name)
                        out.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { input ->
                            out.outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                }
            }
        }
    }
}

/** Includes the shared `:core`/`:api`/`:util`/`:media:*` modules and third-party dependencies in a fat loader jar. */
fun ShadowJar.includeDreamDisplaysXSharedContents() {
    dependencies {
        dreamDisplaysSharedModules.forEach { include(project(it)) }
        dreamDisplaysShadedDependencies.forEach { include(dependency(it)) }
    }
}

/**
 * Relocates the shared third-party packages under `com.dreamdisplaysx.libs` in a fat loader jar.
 * sqlite-jdbc is NOT relocated: on NeoForge it ships as a jar-in-jar instead (upstream #201), and
 * on Fabric/Paper the fat jar bundles it un-relocated so SQLiteJDBCLoader's hard-coded resource
 * lookups keep working.
 */
fun ShadowJar.relocateDreamDisplaysXSharedPackages(prefix: String = "com.dreamdisplaysx.libs") {
    dreamDisplaysShadedPackages.forEach { relocate(it, "$prefix.$it") }
}

/** Excludes sqlite-jdbc's native binaries for platforms this project never runs on (CopySpec variant, for jarJar trimming). */
fun CopySpec.excludeDreamDisplaysXSqliteNativeExtras() {
    dreamDisplaysSqliteNativeExcludes.forEach { exclude(it) }
}

import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import support.chisel.chiselSource
import support.stonecutter.StonecutterVersions
import java.util.*
import org.gradle.api.attributes.java.TargetJvmVersion

/** `Stonecutter` conventions for Kotlin projects. */
plugins {
    java
    id("org.jetbrains.kotlin.jvm")
}

/**
 * `atomicfu` rewrites `atomic(...)` into plain JVM atomics, and to do that it resolves the common
 * superclasses of every class it visits through a class loader. Applying it to *every* module made
 * that resolution run over the loader source sets, which compile `:platform:server`'s chiseled
 * output: on the legacy Forge targets the Minecraft superclass (`ServerPlayer`) then has to be read
 * out of a signed Forge jar, whose `IForgePlayer.class` fails the SHA-384 digest check and aborts
 * the build. Only the modules that actually call `atomic(...)` need the transformer, so apply it
 * there and leave every other module's bytecode untouched.
 */
private val atomicfuModules = setOf(":media:audio", ":platform:client:common")
if (project.path in atomicfuModules) {
    apply(plugin = "org.jetbrains.kotlinx.atomicfu")
}

/** Shared `Stonecutter` version reader, published once by the dreamdisplaysx.stonecutter-versions settings plugin. */
private val scVersions = gradle.extensions.getByType<StonecutterVersions>()

/** Active Minecraft version. */
private val activeVersion = scVersions.active

/** Gets a `Stonecutter` version property for the active Minecraft version. */
private fun scVersion(name: String): String = scVersions.get(name)

/** The Java version to target for the active Minecraft version. */
private val javaVersion = scVersion("java.version").toInt()

/**
 * The JDK used to *compile* the active version. Legacy targets such as 1.18.2 / 1.19.4 / 1.20.1
 * still emit Java 17 bytecode (see [bytecodeTarget]) but some of their third-party dependencies
 * only ship Java 21 class files, so the compiler itself must run on a newer JDK. Versions that
 * declare `java.toolchain` in `versions.json` opt in; everything else keeps [javaVersion].
 */
private val toolchainVersion = scVersions.getOrNull("java.toolchain")?.toInt() ?: javaVersion

/** The lowest Java version to target for all Minecraft versions. */
private val javaFloor: Int = rootProject.file("versions").listFiles()
    ?.filter { it.isDirectory }
    ?.mapNotNull { dir ->
        dir.resolve("gradle.properties").takeIf { it.isFile }?.let { file ->
            Properties().apply { file.inputStream().use { load(it) } }.getProperty("java.version")?.toInt()
        }
    }
    ?.minOrNull() ?: javaVersion

/** The bytecode target for the active Minecraft version. */
private val platformIndependentModules =
    setOf(
        ":api", ":core", ":util", ":media:audio",
        ":platform:proxy", ":platform:proxy:common", ":platform:proxy:velocity", ":platform:proxy:bungeecord",
    )

/** The bytecode target for all Minecraft versions. */
private val bytecodeTarget: Int =
    if (project.path in platformIndependentModules || project.path == ":platform:server") javaFloor else javaVersion

/**
 * Version-sensitive modules (everything outside [platformIndependentModules]: `:platform:server`
 * and its client loaders) get their own build directory per Minecraft version. Without this,
 * switching the active version without a `clean` left Kotlin's incremental-compilation history and
 * the generated chisel output pointed at another version's stale intermediate state, producing
 * mixed-platform "unresolved reference" compile errors — isolating the build directory per version
 * means there's no shared state left to go stale. Version-independent modules keep one shared build
 * directory, since their output never varies by Minecraft version.
 */
if (project.path !in platformIndependentModules) {
    layout.buildDirectory.set(layout.projectDirectory.dir("build/$activeVersion"))
}

/**
 * Some legacy Minecraft targets (e.g., 1.21.1) ship minecraft-dependencies with strictly pins on
 * `Apache Commons` that conflict with the project's newer versions. When a target declares the pinned
 * commons-compress version, force the whole `Apache Commons` set to the Minecraft-bundled versions so
 * resolution succeeds with a single version instead of failing on strictly vs. newer.
 */
scVersions.getOrNull("commons.compress.version")?.let { commonsCompressVersion ->
    configurations.all {
        resolutionStrategy.force(
            "org.apache.commons:commons-compress:$commonsCompressVersion",
            "commons-codec:commons-codec:1.16.0",
            "commons-io:commons-io:2.15.1",
            "org.apache.commons:commons-lang3:3.14.0",
        )
    }
}

/**
 * A detached, Java-21-targeted configuration for compile-only libraries that are themselves built
 * for Java 21 (PlatformWeaver annotations, WorldGuard). Legacy targets compile on a 21 toolchain but
 * emit 17 bytecode, so a plain `compileOnly` would reject those artifacts during variant selection.
 * Resolving them through a configuration that requests `TargetJvmVersion = 21` decouples the
 * artifact's class-file level from the module's own bytecode target.
 */
configurations.findByName("javaNewerCompileApis") ?: configurations.create("javaNewerCompileApis") {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21) }
}

/** Java and Kotlin conventions. */
java {
    toolchain { languageVersion.set(JavaLanguageVersion.of(toolchainVersion)) }
}

/** Every module compiles against the Kotlin stdlib and tests on JUnit 5 with kotlin-test. */
dependencies {
    "compileOnly"(kotlin("stdlib"))
    "testImplementation"(kotlin("stdlib"))
    "testImplementation"(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

/** Kotlin conventions. */
extensions.configure<KotlinJvmProjectExtension> {
    jvmToolchain(toolchainVersion)
}

/** Project conventions. */
tasks.withType<JavaCompile>().configureEach {
    options.encoding = Charsets.UTF_8.name()
    options.release.set(bytecodeTarget)
}

/** Unstable API opt-in. */
tasks.withType<KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(JvmTarget.fromTarget(bytecodeTarget.toString()))
    // Compiling legacy targets on a newer JDK would otherwise link against the newer JDK's
    // class library; pin the API surface to the target release so Java 17 bytecode stays honest.
    if (bytecodeTarget < toolchainVersion) {
        compilerOptions.freeCompilerArgs.add("-Xjdk-release=$bytecodeTarget")
    }
    compilerOptions.optIn.add("com.dreamdisplaysx.api.DreamDisplaysXUnstableApi")
    // The command DSL builds its suggestion lists with `[ ... ]` collection literals.
    compilerOptions.freeCompilerArgs.add("-Xcollection-literals")
}

/**
 * The `LICENSE` file is not included in the source JAR by default, so add it to all JARs.
 * This is required for compliance with the Apache 2.0 license.
 */
tasks.withType<Jar>().configureEach {
    from(rootProject.file("LICENSE"))
}

/**
 * `Stonecutter` only versions the root project (dependency selection); the shared Kotlin code lives
 * in subprojects, so Stonecutter never processes the `//? if >=26.2 { ... //?} else /*...*/`
 * directives in their source. This transform resolves those directives for the active Minecraft
 * version into a generated source directory that `compileKotlin` compiles instead of the checked-in
 * source.
 *
 * Deliberately does *not* repoint the "main" Kotlin source set at the generated directory (an
 * earlier version of this did, via `sourceSets.main.kotlin.setSrcDirs(...)`): IDEs discover a
 * module's Kotlin source roots from that same source-set model, so doing that told every IDE that
 * `src/main/kotlin` isn't source at all — only the generated copy under `build/` is. Overriding
 * just the compile task's own input keeps `src/main/kotlin` as the real, indexable, editable source
 * root, while still compiling the version-resolved copy.
 */
run {
    val minecraftVersion = scVersion("minecraft.version")

    val sourceDir = layout.projectDirectory.dir("src/main/kotlin").asFile
    val chiselDir = layout.buildDirectory.dir("generated/chisel/main/kotlin")

    val chiselSource = tasks.register("chiselSource") {
        val outDir = chiselDir.get().asFile
        if (sourceDir.exists()) {
            inputs.dir(sourceDir).withPathSensitivity(PathSensitivity.RELATIVE)
        }
        inputs.property("minecraftVersion", minecraftVersion)
        outputs.dir(chiselDir)
        doLast {
            outDir.deleteRecursively()
            outDir.mkdirs()
            if (!sourceDir.exists()) return@doLast
            sourceDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                val target = outDir.resolve(file.relativeTo(sourceDir).path)
                target.parentFile.mkdirs()
                target.writeText(chiselSource(file.readLines(), minecraftVersion))
            }
        }
    }

    // Only the "main" compilation reads the chiseled copy; compileTestKotlin keeps compiling the
    // real src/test/kotlin untouched (tasks.withType<KotlinCompile>() would also catch it here).
    //
    // Deferred to afterEvaluate so this runs once the "main" Kotlin source set is fully settled,
    // including anything a consuming project added on top of the default (e.g. platform:client:fabric
    // adds platform:server's own already-chiseled directory here too). Only this project's own raw
    // sourceDir is swapped for its chiselDir; any other directory in the source set — cross-project
    // chisel output — is passed through untouched instead of being silently dropped.
    afterEvaluate {
        val kotlinExtension = extensions.getByType<KotlinJvmProjectExtension>()
        val mainSourceDirs = kotlinExtension.sourceSets.getByName("main").kotlin.srcDirs
        val otherDirs = mainSourceDirs.filterNot { it.absolutePath == sourceDir.absolutePath }
        tasks.named<KotlinCompile>("compileKotlin") {
            dependsOn(chiselSource)
            setSource(listOf(chiselDir) + otherDirs)
        }
    }
}

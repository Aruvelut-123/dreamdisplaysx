import support.shadow.excludeDreamDisplaysXSqliteNativeExtras
import support.shadow.dreamDisplaysBundledJniShimPlatforms
import support.shadow.ExtractFfmpegJniShims
import support.shadow.includeDreamDisplaysXSharedContents
import support.shadow.relocateDreamDisplaysXSharedPackages
import support.stonecutter.StonecutterVersions

plugins {
    id("net.neoforged.moddev")
    id("maven-publish")
    id("dreamdisplaysx.kotlin-conventions")
    id("dreamdisplaysx.native-resources")
    id("dreamdisplaysx.shadow-conventions")
    alias(libs.plugins.platformweaver)
}

repositories {
    mavenCentral()
    maven("https://jitpack.io")
    maven("https://maven.fabricmc.net/")
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://maven.shedaniel.me/") // Cloth Config
    maven(rootProject.layout.projectDirectory.dir(".gradle/loom-cache/remapped_mods")) {
        name = "fabricLoomRemappedMods"
    }
    maven("https://thedarkcolour.github.io/KotlinForForge/")
    maven("https://maven.enginehub.org/repo/")
    maven("https://prmaven.neoforged.net/NeoForge/pr3403")
}

sourceSets.main {
    kotlin.srcDir(project(":platform:server").layout.buildDirectory.dir("generated/chisel/main/kotlin"))
    // Translations live once in :platform:resources and are pulled in here instead of being duplicated per platform.
    // The lang/client/ split is source-tree organization only; vanilla's language system requires the actual
    // jar to have client lang files directly under assets/dreamdisplaysx/lang/, so processResources flattens it back.
    resources.srcDir(project(":platform:resources").file("src/main/resources"))
    resources.exclude("assets/dreamdisplaysx/lang/client/**")
}

platformweaver {
    target = "neoforge"
    chameleonsDir = null
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(":platform:server:chiselSource")
}
tasks.matching { it.name == "sourcesJar" }.configureEach {
    dependsOn(":platform:server:chiselSource")
}

val scVersions = gradle.extensions.getByType<StonecutterVersions>()
val activeStonecutterVersion = scVersions.active
fun scVersion(name: String): String = scVersions.get(name)

fun mainSourceSetOf(path: String): SourceSet =
    project(path).extensions.getByType(SourceSetContainer::class.java).getByName("main")

fun kotlinForForgeVersion(): String = if (scVersion("minecraft.version") == "1.21.1") "5.12.0" else "6.3.0"

val vendoredLibraries: Configuration = configurations.create("vendoredLibraries") {
    isCanBeConsumed = false
    isCanBeResolved = true
    exclude(group = "org.jetbrains.kotlin")
    exclude(group = "org.jetbrains.kotlinx")
    exclude(group = "com.google.code.findbugs", module = "jsr305")
    exclude(group = "com.google.errorprone", module = "error_prone_annotations")
    exclude(group = "com.google.guava")
    exclude(group = "com.google.j2objc", module = "j2objc-annotations")
    exclude(group = "org.checkerframework", module = "checker-qual")
    exclude(group = "org.antlr", module = "antlr4-runtime")
    exclude(group = "org.slf4j")
}

val unpackVendoredLibraries = tasks.register<Sync>("unpackVendoredLibraries") {
    from(vendoredLibraries.elements.map { files -> files.map { zipTree(it) } })
    into(layout.buildDirectory.dir("vendoredLibraries"))
    exclude("module-info.class", "META-INF/versions/**")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

sourceSets.create("vendoredLibraries") {
    output.dir(unpackVendoredLibraries.map { it.destinationDir })
}

val isLegacyObfuscated = scVersion("minecraft.version").startsWith("1.")
if (isLegacyObfuscated) {
    evaluationDependsOn(":platform:client:fabric")
}

configurations.all {
    resolutionStrategy.force("org.slf4j:slf4j-api:2.0.9")
}

// JavaCPP / FFmpeg JNI shims for the non-Windows platforms. The downloaded FFmpeg
// runtime archives for those platforms contain no shims, only the FFmpeg libraries.
val ffmpegJniShims: Configuration = configurations.create("ffmpegJniShims") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

val unpackFfmpegJniShims = tasks.register<ExtractFfmpegJniShims>("unpackFfmpegJniShims") {
    archives.from(ffmpegJniShims)
    outputDirectory.set(layout.buildDirectory.dir("generated/ffmpegJniShims"))
}

dependencies {
    "javaNewerCompileApis"(libs.platformweaverAnnotations)
    compileOnly(files(configurations.getByName("javaNewerCompileApis")))
    compileOnly(libs.luckpermsApi)
    "javaNewerCompileApis"(libs.worldguardApi) {
        exclude(group = "com.google.guava", module = "guava")
        exclude(group = "com.google.code.gson", module = "gson")
        exclude(group = "it.unimi.dsi", module = "fastutil")
    }
    compileOnly(libs.bstats)
    compileOnly("io.papermc.paper:paper-api:${scVersion("paper.api.version")}")
    compileOnly("net.fabricmc:fabric-loader:${scVersion("fabric.loader.version")}")
    compileOnly("me.shedaniel.cloth:cloth-config-neoforge:${scVersion("cloth.config.version")}")
    if (isLegacyObfuscated) {
        compileOnly(project(path = ":platform:client:fabric", configuration = "mappedFabricApiElements"))
    } else {
        compileOnly("net.fabricmc.fabric-api:fabric-api:${scVersion("fabric.api.version")}")
    }
    implementation(project(":platform:client:common"))
    implementation("thedarkcolour:kotlinforforge-neoforge:${kotlinForForgeVersion()}")
    implementation(libs.tomlj)
    implementation(libs.semver4j)
    implementation(libs.exposedCore)
    implementation(libs.exposedJdbc)
    implementation(libs.exposedMigrationJdbc)
    implementation(libs.hikari)
    runtimeOnly(libs.sqliteJdbc)
    jarJar(libs.sqliteJdbc)
    vendoredLibraries(libs.tomlj)
    vendoredLibraries(libs.semver4j)
    vendoredLibraries(libs.caffeine)
    vendoredLibraries(libs.okhttp)
    vendoredLibraries(libs.okio)
    vendoredLibraries(libs.sqliteJdbc)
    vendoredLibraries(libs.exposedCore)
    vendoredLibraries(libs.exposedJdbc)
    vendoredLibraries(libs.exposedMigrationJdbc)
    vendoredLibraries(libs.hikari)
    vendoredLibraries(libs.javacpp)
    vendoredLibraries(libs.ffmpeg)
    shadow(project(":core"))
    shadow(project(":api"))
    shadow(project(":util"))
    shadow(project(":media:runtime"))
    shadow(project(":media:source"))
    shadow(project(":media:player"))
    shadow(project(":media:audio"))
    shadow(project(":platform:client:common"))
    shadow(libs.kotlinxSerializationProtobuf)
    shadow(libs.kotlinxSerializationJson)
    shadow(libs.kotlinStdlib)
    shadow(libs.tomlj)
    shadow(libs.semver4j)
    shadow(libs.caffeine)
    shadow(libs.okhttp)
    shadow(libs.okio)
    shadow(libs.exposedCore)
    shadow(libs.exposedJdbc)
    shadow(libs.exposedMigrationJdbc)
    shadow(libs.hikari)
    shadow(libs.zxingCore)
    shadow(libs.javacpp)
    shadow(libs.ffmpeg)
    dreamDisplaysBundledJniShimPlatforms.forEach { platform ->
        add(ffmpegJniShims.name, "org.bytedeco:ffmpeg:${libs.versions.ffmpeg.get()}:$platform")
        add(ffmpegJniShims.name, "org.bytedeco:javacpp:${libs.versions.javacpp.get()}:$platform")
    }
}

neoForge {
    enable {
        version = scVersion("neoforge.version")
    }
    accessTransformers.from(file("src/main/resources/META-INF/accesstransformer.cfg"))
    mods {
        register("dreamdisplaysx") {
            sourceSet(sourceSets.main.get())
            sourceSet(mainSourceSetOf(":platform:client:common"))
            sourceSet(mainSourceSetOf(":core"))
            sourceSet(mainSourceSetOf(":api"))
            sourceSet(mainSourceSetOf(":util"))
            sourceSet(mainSourceSetOf(":media:runtime"))
            sourceSet(mainSourceSetOf(":media:source"))
            sourceSet(mainSourceSetOf(":media:player"))
            sourceSet(mainSourceSetOf(":media:audio"))
            sourceSet(sourceSets["vendoredLibraries"])
        }
    }
    runs {
        register("neoClient") {
            client()
            // Dev runs get native-library debug logging by default
            environment("DD_NATIVE_LOG", System.getenv("DD_NATIVE_LOG") ?: "debug")
        }
        register("neoServer") {
            server()
            environment("DD_NATIVE_LOG", System.getenv("DD_NATIVE_LOG") ?: "debug")
        }
    }
}

tasks.processResources {
    from(project(":platform:resources").file("src/main/resources/assets/dreamdisplaysx/lang/client")) {
        into("assets/dreamdisplaysx/lang")
    }
    val projectVersion = project.version.toString()
    val neoForgeLoaderRange = scVersion("neoforge.loader.range")
    val minecraftRange = scVersion("neoforge.minecraft.range")
    val javaVersion = scVersion("java.version")
    inputs.property("version", projectVersion)
    inputs.property("neoforgeLoaderRange", neoForgeLoaderRange)
    inputs.property("minecraftRange", minecraftRange)
    inputs.property("javaVersion", javaVersion)
    filesMatching("META-INF/neoforge.mods.toml") {
        expand(
            mapOf(
                "version" to projectVersion,
                "neoforgeLoaderRange" to neoForgeLoaderRange,
                "minecraftRange" to minecraftRange,
            )
        )
    }
    filesMatching(listOf("dreamdisplaysx.mixins.json", "dreamdisplaysx.server.mixins.json")) {
        expand(mapOf("javaVersion" to javaVersion))
    }
    filesMatching("assets/dreamdisplaysx/version.txt") {
        expand(mapOf("version" to projectVersion))
    }
}

java {
    withSourcesJar()
}

val sqliteJdbcJarJarFile = configurations.named("jarJar").map { configuration ->
    configuration.first { it.name.startsWith("sqlite-jdbc-") }
}

val trimmedSqliteJdbcJarJar = tasks.register<Zip>("trimmedSqliteJdbcJarJar") {
    from(sqliteJdbcJarJarFile.map { zipTree(it) })
    excludeDreamDisplaysXSqliteNativeExtras()
    archiveFileName.set(sqliteJdbcJarJarFile.map { it.name })
    destinationDirectory.set(layout.buildDirectory.dir("generated/trimmedJarJar"))
}

tasks.shadowJar {
    configurations = listOf(project.configurations.getByName("shadow"))
    archiveBaseName.set("dreamdisplaysx-neoforge")
    archiveVersion.set("$activeStonecutterVersion-${rootProject.version}")
    includeDreamDisplaysXSharedContents()
    from(unpackFfmpegJniShims)
    relocateDreamDisplaysXSharedPackages()
    from(tasks.named("jarJar")) {
        exclude("META-INF/jarjar/sqlite-jdbc-*.jar")
    }
    from(trimmedSqliteJdbcJarJar) {
        into("META-INF/jarjar")
    }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    archiveVersion.set("$activeStonecutterVersion-${rootProject.version}")
}

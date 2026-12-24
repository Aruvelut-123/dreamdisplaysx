plugins {
    id("dreamdisplaysx.kotlin-conventions")
    id("dreamdisplaysx.serialization-conventions")
    id("dreamdisplaysx.shadow-conventions")
    alias(libs.plugins.platformweaver)
}

platformweaver {
    target = "bungeecord"
    chameleonsDir = null
}

dependencies {
    "javaNewerCompileApis"(libs.platformweaverAnnotations)
    compileOnly(files(configurations.getByName("javaNewerCompileApis")))
    compileOnly(libs.velocityApi)
    compileOnly(libs.bungeecordApi)
    compileOnly(libs.slf4jApi)

    implementation(project(":platform:proxy:common"))
    implementation(project(":core"))
    implementation(libs.kotlinStdlib)
    implementation(libs.kotlinxSerializationProtobuf)
}

tasks.processResources {
    val props = mapOf("version" to rootProject.version.toString())
    inputs.properties(props)
    filteringCharset = Charsets.UTF_8.name()
    filesMatching("bungee.yml") {
        expand(props)
    }
}

tasks.jar {
    enabled = false
}

tasks.shadowJar {
    archiveBaseName.set("dreamdisplaysx-bungeecord")
    val prefix = "com.dreamdisplaysx.libs"
    listOf(
        "kotlin",
        "kotlinx.serialization",
        "kotlinx.io",
    ).forEach { pack ->
        relocate(pack, "$prefix.$pack")
    }
}

tasks.build {
    dependsOn(tasks.shadowJar)
}

tasks.withType<AbstractArchiveTask>().configureEach {
    archiveVersion.set(rootProject.version.toString())
}

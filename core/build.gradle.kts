plugins {
    id("dreamdisplaysx.kotlin-conventions")
    id("dreamdisplaysx.serialization-conventions")
}

dependencies {
    api(project(":api"))
    api(libs.kotlinxSerializationProtobuf)
    compileOnly(libs.slf4jApi)
    testImplementation(libs.slf4jApi)
}

// Regenerates the committed .proto schema artifact from the @Serializable wire classes.
tasks.register<JavaExec>("generateProto") {
    group = "build"
    description = "Regenerates src/main/proto/dreamdisplaysx.proto from the packet classes."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.dreamdisplaysx.core.protocol.common.SchemaExporterKt")
    args(layout.projectDirectory.file("src/main/proto/dreamdisplaysx.proto").asFile.absolutePath)
}

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    id("com.gradleup.shadow")
}

tasks.named<ShadowJar>("shadowJar") {
    archiveClassifier.set("")
    destinationDirectory.set(rootProject.layout.buildDirectory.dir("libs"))
    mergeServiceFiles()
    exclude("META-INF/versions/9/module-info.class")
    // Keep pom.properties: JavaCPP's Loader reads META-INF/maven/.../pom.properties to
    // validate the javacpp-presets version and warns on stderr when it is missing.
    exclude("META-INF/maven/**/pom.xml")
    exclude("META-INF/proguard/**")
    exclude("META-INF/*.kotlin_module")
}

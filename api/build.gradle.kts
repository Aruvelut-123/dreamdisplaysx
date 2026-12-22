plugins {
    id("dreamdisplaysx.kotlin-conventions")
    id("dreamdisplaysx.serialization-conventions")
    `maven-publish`
}

dependencies {
    api(libs.kotlinxSerializationCore)
}

java {
    withSourcesJar()
}

publishing {
    publications {
        create<MavenPublication>("api") {
            artifactId = "dreamdisplaysx-api"
            from(components["java"])
            pom {
                name.set("Dream Displays API")
                description.set("Public API for integrating with Dream Displays.")
            }
        }
    }
}

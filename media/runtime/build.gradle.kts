plugins {
    id("dreamdisplaysx.kotlin-conventions")
}

dependencies {
    api(project(":api"))
    api(project(":util"))
    compileOnly(libs.slf4jApi)
    testImplementation(libs.slf4jApi)
}

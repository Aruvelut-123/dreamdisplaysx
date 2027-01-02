import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import support.stonecutter.StonecutterVersions

subprojects {
    val activeStonecutterVersion = gradle.extensions.getByType<StonecutterVersions>().active

    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        archiveVersion.set("$activeStonecutterVersion-${project.version}")
    }

    tasks.withType<ProcessResources>().configureEach {
        filteringCharset = Charsets.UTF_8.name()
    }
    repositories {
        mavenCentral()
        maven("https://maven.fabricmc.net/")
        maven("https://maven.quiltmc.org/repository/release/")
        maven("https://maven.quiltmc.org/repository/snapshot/")
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://oss.sonatype.org/content/groups/public/")
        maven("https://jitpack.io")
    }

    afterEvaluate {
        val forgeRepos = repositories.filterIsInstance<MavenArtifactRepository>()
            .filter { it.url.host?.equals("maven.minecraftforge.net", ignoreCase = true) == true }
        if (forgeRepos.isNotEmpty()) {
            val hasMirror = repositories.filterIsInstance<MavenArtifactRepository>()
                .any { it.url.host?.equals("maven.creeperhost.net", ignoreCase = true) == true }
            if (!hasMirror) {
                val forgeMirror = repositories.maven {
                    name = "MinecraftForgeMirror"
                    setUrl("https://maven.creeperhost.net/")
                    content {
                        includeGroupByRegex("net\\.minecraftforge.*")
                        includeGroup("de.oceanlabs.mcp")
                        includeGroupByRegex("cpw\\.mods.*")
                        includeGroup("org.spongepowered")
                    }
                }
                val insertAt = repositories.indexOf(forgeRepos.first())
                if (insertAt >= 0) {
                    repositories.remove(forgeMirror)
                    repositories.add(insertAt, forgeMirror)
                }
            }
            forgeRepos.forEach { repo ->
                repo.content {
                    includeGroupByRegex("net\\.minecraftforge.*")
                    includeGroup("de.oceanlabs.mcp")
                    includeGroupByRegex("cpw\\.mods.*")
                    includeGroup("org.spongepowered")
                }
            }
        }
    }
}

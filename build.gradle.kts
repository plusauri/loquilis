import com.vanniktech.maven.publish.MavenPublishBaseExtension

plugins {
    kotlin("multiplatform") version "2.3.20" apply false
    id("com.squareup.wire") version "6.2.0" apply false
    id("org.jetbrains.compose") version "1.11.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.20" apply false
    // Maven Central: POM, sources and javadoc jars, signing and the Central Portal upload, for Kotlin
    // Multiplatform. 0.34.0 is the newest that runs on this build's Gradle 8.8, as in the ui-kit.
    id("com.vanniktech.maven.publish") version "0.34.0" apply false
}

/**
 * The library's release version, written here and nowhere else. A release is a tag `v<version>` on a commit
 * whose build says the same version: `.github/workflows/release.yml` refuses a tag that disagrees, then
 * publishes to Maven Central. Raise it in the commit you mean to release. While it is `0.x`, a minor bump may
 * break callers.
 *
 * This is the library's number. The window's own number, for "which build am I looking at", is
 * `app/.../AppVersion.kt`.
 */
val loquilisVersion = "0.3.4"

allprojects {
    group = "com.plusauri"
    version = loquilisVersion
    // A test stuck on something this system lacks fails with its own name, rather than stalling the whole run. On
    // its own thread, so a thread blocked in a read the timeout cannot interrupt still fails. CI also logs each
    // test as it starts, so a hang that outlives even that shows where it is.
    tasks.withType<Test>().configureEach {
        systemProperty("junit.jupiter.execution.timeout.default", "2m")
        systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
        if (System.getenv("CI") != null) testLogging.events("started", "failed", "skipped") else testLogging.events("failed", "skipped")
    }
}

/**
 * Maven Central, as `com.plusauri:loquilis-model`, `-agents`, `-store` and `-views` (the app is not published).
 * A module publishes by applying `com.vanniktech.maven.publish` and setting its `description`; everything else
 * is here, once. Central wants a full POM and a signature on every file. The release workflow supplies the
 * Central user token and the signing key from the `release` environment's secrets as Gradle properties
 * (`mavenCentralUsername` / `mavenCentralPassword`, `signingInMemoryKey` / `signingInMemoryKeyPassword`).
 * Without a key, as in `publishToMavenLocal`, nothing is signed.
 *
 * A version on Central is permanent: it can never be removed or replaced, so a fix is the next version.
 */
subprojects {
    pluginManager.withPlugin("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> {
            publishToMavenCentral()
            if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()

            pom {
                name.set("Loquilis ${project.name.removePrefix("loquilis-")}")
                description.set(provider { checkNotNull(project.description) { "${project.path} publishes, so it needs a description" } })
                inceptionYear.set("2026")
                url.set("https://github.com/plusauri/loquilis")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("plusauri")
                        name.set("Plusauri, LLC")
                        url.set("https://www.plusauri.com")
                    }
                }
                scm {
                    url.set("https://github.com/plusauri/loquilis")
                    connection.set("scm:git:https://github.com/plusauri/loquilis.git")
                    developerConnection.set("scm:git:ssh://git@github.com/plusauri/loquilis.git")
                }
            }
        }
    }
}

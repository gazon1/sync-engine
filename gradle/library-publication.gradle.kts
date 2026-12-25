// Shared Maven publication configuration for the two production artifacts
// (`:sync-contract` and `:sync-engine`).
//
// The group below is this repository's own Maven namespace. It is deliberately *not* the
// JitPack group: JitPack rewrites the group and the version of the artifacts it publishes
// to the namespace of the requested tag (`com.github.gazon1.sync-engine:<tag>`), so the
// local coordinates and the consumer coordinates differ on purpose. See
// `docs/releasing.md` for the audited mapping.
//
// JitPack builds a tag with `-Pgroup=com.github.gazon1` and rewrites the published group to
// `com.github.gazon1.sync-engine`. The property is therefore honoured when it is present, so
// that the on-demand build starts from the group JitPack asked for; a local build without the
// property publishes under the namespace of this repository.
//
// The version is taken from the `version` property of `gradle.properties`, which
// semantic-release keeps in sync with the released tag. JitPack builds a tag with
// `-Pversion=<tag>`, which overrides that property for the on-demand build, so the
// published version and the requested tag always agree.
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

group = providers.gradleProperty("group").getOrElse("io.github.gazon1.syncengine")
version = providers.gradleProperty("version").getOrElse("0.1.0-SNAPSHOT")

extensions.configure<PublishingExtension> {
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("Sync Engine ${project.name}")
            url.set("https://github.com/gazon1/sync-engine")
            inceptionYear.set("2026")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    distribution.set("repo")
                }
            }
            developers {
                developer {
                    id.set("gazon1")
                    name.set("gazon1")
                }
            }
            scm {
                url.set("https://github.com/gazon1/sync-engine")
                connection.set("scm:git:https://github.com/gazon1/sync-engine.git")
                developerConnection.set("scm:git:ssh://git@github.com/gazon1/sync-engine.git")
            }
        }
    }
}

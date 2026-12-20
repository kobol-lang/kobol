import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.plugins.signing.SigningExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.graalvm.native) apply false
    id("com.gradleup.nmcp") version "1.6.2" apply false
    id("com.gradleup.nmcp.aggregation") version "1.6.2"
}
val centralProjects = listOf(
    project(":compiler"),
    project(":runtime"),
    project(":stdlib"),
)

configure(centralProjects) {
    apply(plugin = "com.gradleup.nmcp")
}

nmcpAggregation {
    centralPortal {
        username = System.getenv("CENTRAL_USERNAME").orEmpty()
        password = System.getenv("CENTRAL_PASSWORD").orEmpty()
        publicationName = "kobol"
    }
}

dependencies {
    centralProjects.forEach { module ->
        add("nmcpAggregation", project(module.path))
    }
}

allprojects {
    group = "org.kobol-lang"
    version = property("kobolVersion") as String   // single source: gradle.properties

    repositories {
        mavenCentral()
    }

    plugins.withId("maven-publish") {
        apply(plugin = "signing")
        plugins.withType<JavaPlugin>().configureEach {
            extensions.configure<JavaPluginExtension> {
                withSourcesJar()
                withJavadocJar()
            }
        }
        extensions.configure<PublishingExtension> {
            publications.withType<MavenPublication>().configureEach {
                pom {
                    name.set("${project.group}:${project.name}")
                    description.set("Kobol language, runtime, or JVM adapter module.")
                    url.set("https://kobol-lang.org/")
                    licenses {
                        license {
                            name.set("Eclipse Public License - v 2.0")
                            url.set("https://www.eclipse.org/legal/epl-2.0/")
                        }
                    }
                    developers {
                        developer {
                            id.set("mrtinkz")
                            name.set("Kobol Lang")
                            url.set("https://github.com/mrtinkz")
                        }
                    }
                    scm {
                        url.set("https://github.com/kobol-lang/kobol")
                        connection.set("scm:git:git://github.com/kobol-lang/kobol.git")
                        developerConnection.set(
                            "scm:git:ssh://git@github.com/kobol-lang/kobol.git",
                        )
                    }
                }
            }
        }

        val signingKey = providers.gradleProperty("signingInMemoryKey").orNull
        val signingPassword = providers.gradleProperty("signingInMemoryKeyPassword").orNull
        if (!signingKey.isNullOrBlank()) {
            extensions.configure<SigningExtension> {
                useInMemoryPgpKeys(
                    providers.gradleProperty("signingInMemoryKeyId").orNull,
                    signingKey,
                    signingPassword,
                )
                sign(
                    extensions.getByType<PublishingExtension>().publications,
                )
            }
        }
    }
}

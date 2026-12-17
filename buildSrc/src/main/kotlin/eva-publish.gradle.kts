import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.SourcesJar
import org.gradle.api.component.AdhocComponentWithVariants

plugins {
    id("org.jetbrains.dokka")
    id("com.vanniktech.maven.publish")
}

// Central counts every uploaded file against a monthly limit, so a release may leave out what nobody consumes.
val skippedModules = providers.gradleProperty("evaPublishSkip")
    .map { modules -> modules.split(",").map(String::trim).filter(String::isNotEmpty).toSet() }
    .getOrElse(setOf())
val unknownModules = skippedModules.filter { rootProject.findProject(":$it") == null }
check(unknownModules.isEmpty()) { "evaPublishSkip names modules that do not exist: $unknownModules" }
val publishTestFixturesSources = providers.gradleProperty("evaPublishTestFixturesSources")
    .map(String::toBooleanStrict)
    .getOrElse(true)
val isSnapshot = version.toString().endsWith("-SNAPSHOT")

mavenPublishing {
    if (project.name in skippedModules) {
        println("Not publishing $group:${project.name}:$version")
    } else {
        println("Publishing artifact $group:${project.name}:$version")
        publishToMavenCentral()
    }

    // A snapshot publishes its jars only. Each sources or javadoc jar, with its checksums, is more uploads to
    // Sonatype, which answers 429 Too Many Requests when a snapshot has too many. Releases keep both.
    if (isSnapshot) {
        plugins.withId("org.jetbrains.kotlin.jvm") {
            configure(KotlinJvm(javadocJar = JavadocJar.None(), sourcesJar = SourcesJar.None()))
        }
    }

    signAllPublications()

    pom {
        name = "eva"
        description = "Kotlin open-source framework, which helps you to write your code in DDD style and using CQRS approach."
        url = "https://github.com/razz-team/eva"
        licenses {
            license {
                name = "The Apache License, Version 2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
            }
        }
        scm {
            connection = "https://github.com/razz-team/eva"
            url = "https://github.com/razz-team/eva"
        }
        developers {
            developer {
                name = "razz-team"
            }
        }
    }
}

if (!publishTestFixturesSources && !isSnapshot) {
    plugins.withId("java-test-fixtures") {
        // vanniktech adds this variant in its own afterEvaluate, registered before this one
        afterEvaluate {
            (components["java"] as AdhocComponentWithVariants)
                .withVariantsFromConfiguration(configurations["testFixturesSourcesElements"]) { skip() }
        }
    }
}

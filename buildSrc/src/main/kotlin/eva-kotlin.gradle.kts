import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED
import org.gradle.api.tasks.testing.logging.TestLogEvent.STANDARD_ERROR
import org.gradle.api.tasks.testing.logging.TestLogEvent.STANDARD_OUT
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    java
    kotlin("jvm")
    id("java-library")
    id("io.gitlab.arturbosch.detekt")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val libs = the<org.gradle.accessors.dm.LibrariesForLibs>()

tasks.test {
    useJUnitPlatform()
    testLogging {
        events(FAILED, STANDARD_OUT, STANDARD_ERROR)
        exceptionFormat = TestExceptionFormat.FULL
        showCauses = true
        showStackTraces = true
    }
    jvmArgumentProviders.add(LogbackTestConfig(rootProject.file("buildSrc/src/main/resources/logback-test.xml")))
}

apply<ProjectsPlugin>()

dependencies {
    detektPlugins(libs.detekt.formatting)

    listOf(
        libs.kotlin.bom,
        libs.kotlinx.serialization.bom,
        libs.kotlinx.coroutines.bom,
        libs.jooq.bom,
        libs.opentelemetry.instrumentation.bom,
        libs.opentelemetry.instrumentation.alpha.bom,
        libs.jackson.bom,
    ).forEach {
        api(platform(it))
        implementation(platform(it))
    }

    listOf(
        libs.kotest.bom,
    ).forEach {
        testImplementation(platform(it))
    }

    api(libs.kotlinx.serialization)
    api(libs.kotlinx.serialization.json)
    api(libs.kotlin.coroutines)

    testImplementation(libs.mockk)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotest.assertions.json)
    testImplementation(libs.kotest.runner)

    testRuntimeOnly(libs.logback)
}

tasks.compileJava {
    options.release.set(21)
}
tasks.compileKotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21
        allWarningsAsErrors = true
        freeCompilerArgs = listOf(
            "-opt-in=kotlin.RequiresOptIn",
            "-Xconsistent-data-class-copy-visibility",
        )
        returnValueCheckerMode = ReturnValueCheckerMode.Disabled
    }
}
tasks.compileTestJava {
    options.release.set(21)
}
tasks.compileTestKotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21
        freeCompilerArgs = listOf("-opt-in=kotlin.RequiresOptIn")
        returnValueCheckerMode = ReturnValueCheckerMode.Disabled
    }
}
plugins.withId("java-test-fixtures") {
    tasks.named<JavaCompile>("compileTestFixturesJava") {
        enabled = true
        options.release.set(21)
    }
    tasks.named<KotlinCompile>("compileTestFixturesKotlin") {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21
            freeCompilerArgs = listOf()
            returnValueCheckerMode = ReturnValueCheckerMode.Disabled
        }
    }
}

tasks.jar {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

detekt {
    autoCorrect = true
    parallel = true
    config.setFrom(files("$rootDir/buildSrc/src/main/resources/detekt-config.yml"))
}

tasks.detekt {
    jvmTarget = "18" // detekt is not ready for 21
    reports {
        html.required.set(false)
        xml.required.set(false)
        txt.required.set(false)
        sarif.required.set(false)
    }
}

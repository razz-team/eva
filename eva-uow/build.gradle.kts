import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("eva-kotlin")
    id("java-test-fixtures")
    id("eva-publish")
}

kotlin.target.compilations.getByName("testFixtures") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

tasks.withType<KotlinCompile>().configureEach {
    friendPaths.from(
        rootProject.project("eva-domain").layout.buildDirectory.dir("classes/kotlin/main"),
        rootProject.project("eva-events").layout.buildDirectory.dir("classes/kotlin/main"),
        rootProject.project("eva-repository").layout.buildDirectory.dir("classes/kotlin/main"),
    )
}

dependencies {
    implementation(libs.kotlin.stdlib)
    implementation(libs.kotlin.reflect)
    implementation(libs.kotlin.coroutines)
    implementation(libs.kotlin.logging)

    api(project(eva.eva_idempotency_key))
    api(project(eva.eva_domain))
    api(project(eva.eva_events))
    api(project(eva.eva_tracing))
    api(project(eva.eva_persistence))
    implementation(project(eva.eva_repository))

    testImplementation(libs.opentelemetry.sdk.testing)
    testImplementation(libs.kctfork.core)
    testImplementation(project(eva.eva_migrations))
    testImplementation(project(eva.eva_persistence))
    testImplementation(project(eva.eva_persistence_jdbc))
    testImplementation(project(eva.eva_persistence_vertx))
    testImplementation(project(eva.eva_test))
    testImplementation(project(eva.eva_serialization))
    testImplementation(project(eva.eva_uow_params_kotlinx))
    testImplementation(testFixtures(project(eva.eva_domain)))
    testImplementation(testFixtures(project(eva.eva_uow)))
    testImplementation(testFixtures(project(eva.eva_repository)))
    testImplementation(testFixtures(project(eva.eva_persistence)))

    testFixturesImplementation(libs.kotlin.coroutines)
    testFixturesImplementation(project(eva.eva_uow_params_kotlinx))
    testFixturesImplementation(project(eva.eva_repository))
    testFixturesImplementation(testFixtures(project(eva.eva_repository)))
    testFixturesImplementation(testFixtures(project(eva.eva_domain)))
    testFixturesImplementation(testFixtures(project(eva.eva_persistence)))
}

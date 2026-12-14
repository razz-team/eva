import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("eva-kotlin")
    id("eva-publish")
}

tasks.withType<KotlinCompile>().configureEach {
    friendPaths.from(
        rootProject.project("eva-domain").layout.buildDirectory.dir("classes/kotlin/main"),
        rootProject.project("eva-repository").layout.buildDirectory.dir("classes/kotlin/main"),
    )
}

dependencies {
    implementation(platform(libs.kotest.bom))
    implementation(platform(libs.testcontainers.bom))

    implementation(project(eva.eva_domain))
    implementation(project(eva.eva_repository))
    implementation(project(eva.eva_uow))
    implementation(project(eva.eva_saga))
    implementation(project(eva.eva_migrations))
    implementation(project(eva.eva_persistence_jdbc))
    implementation(project(eva.eva_persistence_vertx))
    api(testFixtures(project(eva.eva_uow)))
    // runWitnessed runs a spec body under the fixtures' universal `mutating { }`
    api(testFixtures(project(eva.eva_domain)))

    implementation(libs.kotlin.reflect)
    implementation(libs.postgres)
    implementation(libs.kotest.runner)
    implementation(libs.mockk)
    implementation(libs.hikari)
    implementation(libs.testcontainers.postgres)
    implementation(libs.kotlin.logging)
    implementation(libs.flyway)
    implementation(libs.flyway.postgres)
    implementation(libs.opentelemetry.sdk.testing)

    testImplementation(testFixtures(project(eva.eva_repository)))
}

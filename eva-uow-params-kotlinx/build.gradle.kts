plugins {
    id("eva-kotlin")
    id("eva-publish")
}

dependencies {
    api(project(eva.eva_uow))
    implementation(project(eva.eva_serialization))

    testImplementation(testFixtures(project(eva.eva_domain)))
    testImplementation(project(eva.eva_uow_params_kotlinx_compiler))
    testImplementation(libs.kctfork.core)
    testImplementation(libs.kotlin.serialization.compiler.plugin.embeddable)
}

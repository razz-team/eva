plugins {
    id("eva-kotlin")
    id("eva-publish")
}

dependencies {
    implementation(libs.kotlin.reflect)

    api(project(eva.eva_domain))
    implementation(project(eva.eva_serialization))
}

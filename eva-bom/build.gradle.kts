plugins {
    `java-platform`
    id("eva-publish")
}

javaPlatform {
    allowDependencies()
}

dependencies {
    api(platform(libs.kotlin.bom))
    api(platform(libs.kotlinx.coroutines.bom))
    api(platform(libs.kotlinx.serialization.bom))
    api(platform(libs.opentelemetry.instrumentation.bom))
    api(platform(libs.opentelemetry.instrumentation.alpha.bom))
    api(platform(libs.micrometer.bom))
    api(platform(libs.jooq.bom))
    api(platform(libs.jackson.bom))
    api(platform(libs.testcontainers.bom))
    api(platform(libs.kotest.bom))

    constraints {
        // a release leaves out EvaPublishing.onRequest, and the BOM must not pin versions that do not exist
        listOf(
            "eva-domain",
            "eva-eventbus",
            "eva-events",
            "eva-events-db-schema",
            "eva-idempotency-key",
            "eva-jooq",
            "eva-migrations",
            "eva-paging",
            "eva-persistence",
            "eva-persistence-jdbc",
            "eva-persistence-vertx",
            "eva-repository",
            "eva-saga",
            "eva-serialization",
            "eva-test",
            "eva-tracing",
            "eva-uow",
            "eva-uow-params-jackson",
            "eva-uow-params-kotlinx",
            "eva-uow-params-kotlinx-compiler",
        ).filterNot { it in EvaPublishing.onRequest }.forEach { api("team.razz.eva:$it:$version") }

        // gradle plugins are not included in the BOMs
        api(libs.kotlin.plugin.get().toString())
        api(libs.kotlin.serialization.plugin.get().toString())

        // no BOM available
        api(libs.mockk)
    }
}

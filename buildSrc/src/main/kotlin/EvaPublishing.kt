object EvaPublishing {
    // Central counts every uploaded file against a monthly limit, so a release leaves out modules nobody consumes.
    val onRequest = setOf("eva-eventbus", "eva-uow-params-jackson")
}

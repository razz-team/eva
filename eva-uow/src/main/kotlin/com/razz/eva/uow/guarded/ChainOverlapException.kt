package com.razz.eva.uow.guarded

import com.razz.eva.domain.ModelId

/**
 * Thrown when a unit of work in a chain, or a child it composes, reads or registers a guarded model that an earlier
 * unit of the chain changed. It is thrown before anything is written.
 */
class ChainOverlapException internal constructor(uowName: String, modelId: ModelId<*>) : IllegalStateException(
    "${uowName.ifEmpty { "A unit of work" }} may not read or register ${modelId.stringValue()}: an earlier unit of " +
        "this chain changed it. A chain decides and writes each guarded model in one unit: write it in the unit " +
        "that changed it",
)

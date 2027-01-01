package com.razz.eva.events

import com.razz.eva.domain.Principal
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** What a `ModelWithPrincipalEvent` publishes in front of its own fields. */
@Serializable
internal data class PrincipalPart(
    val principalId: String,
    val principalName: String,
    val principalContext: Map<String, String>,
) {
    constructor(principal: Principal<*>) : this(
        principalId = principal.id.toString(),
        principalName = principal.name.toString(),
        principalContext = principal.context(),
    )

    fun json(): JsonObject = Json.encodeToJsonElement(serializer(), this).jsonObject
}

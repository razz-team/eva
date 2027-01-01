package com.razz.eva.events

/** Says what keeps a versioned event from being published. */
internal class UnfitEventException(message: String) : IllegalStateException(message)

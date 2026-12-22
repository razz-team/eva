package com.razz.eva.examples.changes.user

import com.razz.eva.domain.LookupQueries

interface UserQueries : LookupQueries<User.Id, User> {

    class UserNotFoundException private constructor(
        message: String,
    ) : IllegalStateException(message) {
        constructor(id: User.Id) : this("User is not found for ${id.id}")
    }

    override fun notFound(id: User.Id): RuntimeException = UserNotFoundException(id)
}

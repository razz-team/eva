package com.razz.eva.domain

import com.razz.eva.domain.ModelState.PersistentState.Companion.persistentState
import com.razz.eva.domain.Version.Companion.V1
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import java.util.UUID
import java.util.UUID.randomUUID

@JvmInline value class NoteId(override val id: UUID) : ModelId<UUID>

class Note(id: NoteId) : Model<NoteId, ModelEvent<NoteId>>(id, persistentState(V1, null))

class NoteNotFoundException(id: NoteId) : IllegalStateException("Note is not found for ${id.id}")

interface NoteQueries : LookupQueries<NoteId, Note> {
    override fun notFound(id: NoteId): RuntimeException = NoteNotFoundException(id)
}

class LookupQueriesSpec : ShouldSpec({

    val note = Note(NoteId(randomUUID()))
    val stored = object : NoteQueries {
        override suspend fun find(id: NoteId) = note.takeIf { it.id() == id }
        override suspend fun list(ids: Collection<NoteId>) = listOf(note).filter { it.id() in ids }
    }

    should("get the model find has") {
        stored.get(note.id()) shouldBe note
    }

    should("throw the model's own exception for an unknown id") {
        val unknown = NoteId(randomUUID())
        shouldThrow<NoteNotFoundException> { stored.get(unknown) }.message shouldBe
            "Note is not found for ${unknown.id}"
    }

    should("answer a call through Queries from a stub of the model's own interface") {
        val mocked = mockk<NoteQueries> { coEvery { get(note.id()) } returns note }
        val queries: Queries<NoteId, Note> = mocked
        queries.get(note.id()) shouldBe note
    }
})

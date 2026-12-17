package mx.edu.orizaba.nahuatlcorpus.corpus.application

import kotlin.test.*
import org.junit.jupiter.api.Test
import kotlinx.serialization.json.Json
import mx.edu.orizaba.nahuatlcorpus.corpus.*
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.*
import mx.edu.orizaba.nahuatlcorpus.corpus.ports.CorpusStore
import mx.edu.orizaba.nahuatlcorpus.corpus.ports.Projection

class CorpusEventsTest {
    private val store = MemoryStore()
    private val events = CorpusEvents(store)

    @Test
    fun closureBeforeRecordingConvergesWithOnlyCorrectTakes() {
        val record = RecordingFixture()
        apply(record.verdict(1, true), record.verdict(2, false), record.verdict(3, true), record.close("PARTIAL", 2))
        assertTrue(store.entries.isEmpty())
        apply(record.announce(), record.take(1), record.take(2), record.submit())
        assertTrue(store.entries.isEmpty())
        apply(record.take(3))
        val entry = store.entries.getValue(record.id)
        assertEquals(listOf(1, 3), entry.takes.map(Take::number))
        assertEquals("s3://recordings/original/ab/cd/abcd" + "0".repeat(60) + ".wav", entry.takes.first().audio.uri)
        assertEquals("REG-000045", entry.code)
        assertEquals(closed, entry.admittedAt)
    }

    @Test
    fun laterClosuresUpdateOrRemoveAnEntryAndDeletionBlocksStaleReviews() {
        val record = RecordingFixture()
        record.messages(3).forEach { it.sendTo(events) }
        apply(record.verdict(3, false, later), record.close("PARTIAL", 2, later))
        assertEquals(listOf(1, 2), store.entries.getValue(record.id).takes.map(Take::number))
        assertEquals(closed, store.entries.getValue(record.id).admittedAt)
        apply(record.close("CORRECTION_REQUESTED", 2, later))
        assertTrue(store.entries.isEmpty())
        apply(record.close("PARTIAL", 2, later), record.delete())
        assertTrue(store.entries.isEmpty())
        apply(record.verdict(1, true), record.close("PARTIAL", 1))
        assertNull(store.states.getValue(record.id).review)
    }

    @Test
    fun pseudonymsRemainStableAcrossTopicsAndReplayWithoutRetainingPrivateFields() {
        val a = RecordingFixture()
        val b = RecordingFixture(user = a.user, code = 46)
        val c = RecordingFixture(code = 47)
        val messages = (a.messages(1).filter { it.topic != identity } + b.messages(2) + c.messages(3))
        messages.forEach { it.sendTo(events) }
        val before = store.entries.toMap()
        messages.forEach { it.sendTo(events) }
        assertEquals(before, store.entries)
        assertEquals(before.getValue(a.id).speaker, before.getValue(b.id).speaker)
        assertNotEquals(before.getValue(a.id).speaker, before.getValue(c.id).speaker)
        val serialized = Json.encodeToString(store.entries) + Json.encodeToString(store.states)
        for (privateField in listOf(a.user, c.user, "Nombre privado", "Nota privada", "private@example.invalid")) {
            assertFalse(privateField in serialized)
        }
    }

    private fun apply(vararg messages: Message) = messages.forEach { it.sendTo(events) }

    private class MemoryStore : CorpusStore, Projection {
        val states = mutableMapOf<String, Working>()
        val entries = mutableMapOf<String, Entry>()
        private val mappings = mutableMapOf<String, String>()
        private val processed = mutableSetOf<String>()

        override fun process(eventId: String, change: (Projection) -> Unit) {
            if (eventId in processed) return
            change(this)
            processed += eventId
        }

        override fun speakerId(userId: String) = mappings.getOrPut(userId, ::uuid)
        override fun working(id: String) = states[id] ?: Working()
        override fun save(id: String, working: Working) {
            states[id] = working
            val next = working.entry(emptyList())
            if (next == null) entries.remove(id) else entries[id] = next
        }

        override fun list(filter: EntryFilter, page: PageRequest?): EntryPage = error("Unused")
        override fun stats(): Stats = error("Unused")
        override fun freeze(id: String, filter: EntryFilter, at: String): Release? = error("Unused")
        override fun release(id: String): Release? = error("Unused")
    }
}

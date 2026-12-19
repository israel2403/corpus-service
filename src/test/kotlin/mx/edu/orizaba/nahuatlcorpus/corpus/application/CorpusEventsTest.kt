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

    @Test
    fun cleanedCopiesJoinTheirTakesWhicheverEventArrivesFirst() {
        val record = RecordingFixture()
        val first = "11" + "1".repeat(62)
        val second = "22" + "2".repeat(62)
        apply(record.cleaned(second))
        apply(record.userSnapshot(), record.announce(), record.take(1, first), record.take(2, second), record.submit(),
            record.verdict(1, true), record.verdict(2, true), record.close("PARTIAL", 2))
        var takes = store.entries.getValue(record.id).takes
        assertNull(takes[0].cleaned)
        assertEquals("s3://cleaned/noisereduce-sg/22/22/$second.wav", takes[1].cleaned?.uri)
        assertEquals("s3://recordings/original/22/22/$second.wav", takes[1].audio.uri)

        val late = record.cleaned(first)
        apply(late, late)
        takes = store.entries.getValue(record.id).takes
        assertEquals(CleanedAudio("s3://cleaned/noisereduce-sg/11/11/$first.wav", "e".repeat(64), "noisereduce-sg",
            "3.0.3", 12.5, 20.25), takes[0].cleaned)

        apply(record.cleaned(first, version = "4.0"))
        assertEquals("4.0", store.entries.getValue(record.id).takes[0].cleaned?.methodVersion)
    }

    @Test
    fun deletionDropsCleanedCopiesAndIgnoresOlderOnes() {
        val record = RecordingFixture()
        record.messages(3).forEach { it.sendTo(events) }
        apply(record.cleaned(takeHash), record.delete())
        assertTrue(store.states.getValue(record.id).cleaned.isEmpty())
        apply(record.cleaned(takeHash, at = closed))
        assertTrue(store.states.getValue(record.id).cleaned.isEmpty())
    }

    @Test
    fun cleanedEventsMustPointIntoTheCleanedBucket() {
        val record = RecordingFixture()
        for (uri in listOf("s3://recordings/original/ab/cd/$takeHash.wav", "https://example.invalid/a.wav",
                "s3://cleaned/noisereduce-sg/ab/cd/$takeHash.wav?x")) {
            assertFails { record.cleaned(takeHash, uri = uri).sendTo(events) }
        }
        assertFails { record.cleaned("not-a-hash").sendTo(events) }
        assertTrue(store.states.isEmpty())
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

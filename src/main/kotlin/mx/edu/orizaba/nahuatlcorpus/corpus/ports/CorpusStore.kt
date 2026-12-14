package mx.edu.orizaba.nahuatlcorpus.corpus.ports

import mx.edu.orizaba.nahuatlcorpus.corpus.domain.EntryFilter
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.EntryPage
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.PageRequest
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.Release
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.Stats
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.Working

interface Projection {
    fun speakerId(userId: String): String
    fun working(id: String): Working
    fun save(id: String, working: Working)
}

interface CorpusStore {
    fun process(eventId: String, change: (Projection) -> Unit)
    fun list(filter: EntryFilter, page: PageRequest?): EntryPage
    fun stats(): Stats
    fun freeze(id: String, filter: EntryFilter, at: String): Release?
    fun release(id: String): Release?
}

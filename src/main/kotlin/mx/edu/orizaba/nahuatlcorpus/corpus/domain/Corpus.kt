package mx.edu.orizaba.nahuatlcorpus.corpus.domain

import java.time.Instant
import kotlinx.serialization.Serializable
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource

data class Problem(val code: ErrorCode, val source: ErrorSource? = null, val meta: kotlinx.serialization.json.JsonObject? = null)

@Serializable
data class EntryText(val original: String, val spanish: String?, val translationState: String)
@Serializable
data class Speaker(val pseudoId: String, val sex: String? = null, val ageGroup: String? = null)
@Serializable
data class Audio(val uri: String, val sha256: String, val format: String, val sampleRate: Int)
/** The noise-reduced copy of a take, made by audio-cleaning-service. The original is kept. */
@Serializable
data class CleanedAudio(
    val uri: String, val sha256: String, val method: String, val methodVersion: String,
    val snrBeforeDb: Double, val snrAfterDb: Double,
)
@Serializable
data class Take(
    val number: Int, val style: String, val durationMs: Long, val audio: Audio, val cleaned: CleanedAudio? = null,
)
@Serializable
data class Review(val result: String, val correctTakes: Int, val closedAt: String)
@Serializable
data class Provenance(val source: String = "recorded")

@Serializable
data class Entry(
    val code: String,
    val variant: String,
    val kind: String,
    val category: String,
    val text: EntryText,
    val speaker: Speaker,
    val takes: List<Take>,
    val review: Review,
    val releases: List<String>,
    val admittedAt: String,
    val updatedAt: String,
    val language: String = "nah",
    val provenance: Provenance = Provenance(),
)

@Serializable
data class Metadata(
    val code: String, val variant: String, val kind: String, val category: String,
    val text: EntryText, val speaker: Speaker,
)

@Serializable
data class Working(
    val metadata: Metadata? = null,
    val submitted: Boolean = false,
    val takes: Map<Int, Take> = emptyMap(),
    /** Cleaned copies by the original's SHA-256, so they apply whichever event arrives first. */
    val cleaned: Map<String, CleanedAudio> = emptyMap(),
    val verdicts: Map<Int, Decision> = emptyMap(),
    val review: Review? = null,
    val admittedAt: String? = null,
    val deletedAt: String? = null,
    val updatedAt: String? = null,
) {
    fun entry(releases: List<String>): Entry? {
        val info = metadata ?: return null
        val closed = review ?: return null
        if (!submitted || closed.result !in setOf("COMPLETE", "PARTIAL") || closed.correctTakes <= 0) return null
        val accepted = takes.values.filter { verdicts[it.number]?.correct == true }.sortedBy(Take::number)
            .map { it.copy(cleaned = cleaned[it.audio.sha256]) }
        if (accepted.size != closed.correctTakes) return null
        return Entry(info.code, info.variant, info.kind, info.category, info.text, info.speaker,
            accepted, closed, releases, admittedAt ?: closed.closedAt, updatedAt ?: closed.closedAt)
    }

    fun sinceDelete(time: String): Boolean =
        deletedAt?.let { Instant.parse(time) > Instant.parse(it) } ?: true

    fun touch(time: String): Working =
        if (updatedAt?.let { Instant.parse(it) >= Instant.parse(time) } == true) this else copy(updatedAt = time)
}

@Serializable
data class Decision(val correct: Boolean, val at: String)

@Serializable
data class EntryFilter(
    val variant: String? = null, val category: String? = null, val kind: String? = null, val release: String? = null,
)

data class PageRequest(val number: Int, val size: Int) {
    val offset: Long get() = (number - 1).toLong() * size
}

data class EntryPage(val entries: List<Pair<String, Entry>>, val total: Long)
@Serializable
data class BucketCount(val value: String?, val count: Long)
@Serializable
data class Totals(val entries: Long, val takes: Long, val speakers: Long)
@Serializable
data class Stats(
    val totals: Totals, val byVariant: List<BucketCount>, val byCategory: List<BucketCount>,
    val byKind: List<BucketCount>, val bySex: List<BucketCount>, val byAgeGroup: List<BucketCount>,
)

@Serializable
data class Release(
    val createdAt: String, val entryCount: Int, val filter: EntryFilter, val entryIds: List<String>,
    val manifestUri: String? = null,
)

package mx.edu.orizaba.nahuatlcorpus.corpus.application

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.Audio
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.CleanedAudio
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.Decision
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.EntryText
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.Metadata
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.Review
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.Speaker
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.Take
import mx.edu.orizaba.nahuatlcorpus.corpus.ports.CorpusStore
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull

@Serializable
data class Envelope(val eventId: String, val type: String, val version: Int, val occurredAt: String, val data: JsonObject)

class CorpusEvents(private val store: CorpusStore) {
    fun accept(topic: String, key: String, value: String) {
        val event = Json { ignoreUnknownKeys = true }.decodeFromString<Envelope>(value)
        val eventId = UUID.fromString(event.eventId).toString()
        store.process(eventId) { projection ->
            val data = event.data
            val types = when (topic) {
                "identity.users" -> setOf("UserRegistered", "UserUpdated")
                "recording.contributions" -> setOf("ContributionAnnounced", "TakeStored", "ContributionSubmitted", "ContributionDeleted")
                "review.verdicts" -> setOf("TakeVerdictGiven", "CorrectionRequested", "ReviewClosed")
                "audio.cleaned" -> setOf("TakeCleaned")
                else -> emptySet()
            }
            if (event.type !in types) return@process
            require(event.version == 1)
            val idField = when (event.type) {
                "UserRegistered", "UserUpdated" -> "userId"
                "ContributionAnnounced" -> "id"
                else -> "contributionId"
            }
            val id = data.uuid(idField)
            require(id == key)
            if (topic == "identity.users") {
                projection.speakerId(id)
                return@process
            }
            // The closure already represents correction status. No notes or actor IDs are retained.
            if (event.type == "CorrectionRequested") return@process
            val at = Instant.parse(event.occurredAt).toString()
            val current = projection.working(id)
            if (topic in setOf("review.verdicts", "audio.cleaned") && !current.sinceDelete(at)) return@process
            val updated = when (event.type) {
                "ContributionAnnounced" -> current.copy(metadata = Metadata(
                    "REG-" + data.text("publicCode").toLong().toString().padStart(6, '0'),
                    data.text("variantCode"), data.text("kind"), data.text("categoryCode"),
                    EntryText(data.text("nahuatlText"), data.optionalText("spanishText"), data.text("translationState")),
                    Speaker(projection.speakerId(data.uuid("contributorId"))),
                ))
                "ContributionSubmitted" -> current.copy(submitted = true)
                "TakeStored" -> {
                    val number = data.text("number").toInt().also { require(it in 1..3) }
                    val hash = data.sha256("sha256")
                    val uri = "s3://recordings/original/${hash.take(2)}/${hash.substring(2, 4)}/$hash.wav"
                    val take = Take(number, data.text("style"), data.text("durationMs").toLong(),
                        Audio(uri, hash, "wav", data.text("sampleRate").toInt()))
                    current.copy(takes = current.takes + (number to take))
                }
                "TakeCleaned" -> {
                    val original = data.sha256("originalSha256")
                    val uri = data.text("cleanedUri").also { require(cleanedUri.matches(it)) }
                    val copy = CleanedAudio(uri, data.sha256("cleanedSha256"), data.text("method"),
                        data.text("methodVersion"), data.text("snrBeforeDb").toDouble(), data.text("snrAfterDb").toDouble())
                    current.copy(cleaned = current.cleaned + (original to copy))
                }
                "TakeVerdictGiven" -> {
                    val number = data.text("takeNumber").toInt().also { require(it in 1..3) }
                    val verdict = data.text("verdict").also { require(it in setOf("CORRECT", "INCORRECT")) }
                    current.copy(verdicts = current.verdicts + (number to Decision(verdict == "CORRECT", at)))
                }
                "ReviewClosed" -> current.copy(review = Review(data.text("result"), data.text("correctTakes").toInt(),
                    Instant.parse(data.text("closedAt")).toString()))
                "ContributionDeleted" -> current.copy(
                    metadata = null, submitted = false, takes = emptyMap(), cleaned = emptyMap(), admittedAt = null, deletedAt = at,
                    verdicts = current.verdicts.filterValues { Instant.parse(it.at) > Instant.parse(at) },
                    review = current.review?.takeIf { Instant.parse(it.closedAt) > Instant.parse(at) },
                )
                else -> error("Unsupported event")
            }
            val state = updated.touch(at)
            val entry = state.entry(emptyList())
            projection.save(id, state.copy(admittedAt = entry?.admittedAt ?: state.admittedAt))
        }
    }

    private fun JsonObject.text(key: String) = requireNotNull(optionalText(key))
    private fun JsonObject.optionalText(key: String): String? =
        (get(key)?.takeUnless { it == JsonNull } as? JsonPrimitive)?.content
    private fun JsonObject.uuid(key: String) = UUID.fromString(text(key)).toString()
    private fun JsonObject.sha256(key: String) = requireNotNull(Sha256.fromHex(text(key)).getOrNull()).toHex()

    private companion object {
        val cleanedUri = Regex("^s3://cleaned/[a-z0-9-]+/[0-9a-f]{2}/[0-9a-f]{2}/[0-9a-f]{64}\\.wav$")
    }
}

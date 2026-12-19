package mx.edu.orizaba.nahuatlcorpus.corpus

import java.util.UUID
import kotlinx.serialization.json.*
import mx.edu.orizaba.nahuatlcorpus.corpus.application.CorpusEvents
import mx.edu.orizaba.nahuatlcorpus.corpus.application.Envelope

internal const val recording = "recording.contributions"
internal const val review = "review.verdicts"
internal const val identity = "identity.users"
internal const val cleaning = "audio.cleaned"
internal val takeHash = "abcd" + "0".repeat(60)
internal const val started = "2026-12-14T10:00:00Z"
internal const val closed = "2026-12-14T11:00:00Z"
internal const val later = "2026-12-14T12:00:00Z"
internal fun uuid() = UUID.randomUUID().toString()

internal data class Message(val topic: String, val key: String, val envelope: Envelope) {
    val value: String get() = Json.encodeToString(envelope)
    fun sendTo(events: CorpusEvents) = events.accept(topic, key, value)
}

internal class RecordingFixture(
    val id: String = uuid(),
    val user: String = uuid(),
    private val code: Int = 45,
    private val variant: String = "zongolica-ver",
    private val kind: String = "WORD",
    private val category: String = "naturaleza",
) {
    fun userSnapshot() = message(identity, user, "UserRegistered", started) {
        put("userId", user); put("name", "Nombre privado"); put("email", "private@example.invalid")
    }

    fun announce() = message(recording, id, "ContributionAnnounced", started) {
        put("id", id); put("publicCode", code); put("contributorId", user); put("contributorName", "Nombre privado")
        put("variantCode", variant); put("kind", kind); put("categoryCode", category)
        put("nahuatlText", "Ātl"); put("spanishText", "Agua"); put("translationState", "COMPLETE")
        put("notes", "Nota privada")
    }

    fun take(number: Int, sha256: String = takeHash) = contribution(recording, "TakeStored", started) {
        put("number", number); put("style", listOf("NORMAL", "SLOWER", "EXPRESSIVE")[number - 1])
        put("durationMs", 1000); put("sha256", sha256); put("sampleRate", 44_100)
    }

    fun cleaned(
        original: String,
        at: String = closed,
        version: String = "3.0.3",
        uri: String = "s3://cleaned/noisereduce-sg/${original.take(2)}/${original.substring(2, 4)}/$original.wav",
    ) = contribution(cleaning, "TakeCleaned", at) {
        put("number", 1); put("originalSha256", original); put("cleanedUri", uri)
        put("cleanedSha256", "e".repeat(64)); put("method", "noisereduce-sg"); put("methodVersion", version)
        put("durationMs", 1000); put("snrBeforeDb", 12.5); put("snrAfterDb", 20.25)
    }

    fun submit() = contribution(recording, "ContributionSubmitted", started)

    fun delete() = contribution(recording, "ContributionDeleted", later)

    fun verdict(number: Int, correct: Boolean, at: String = closed) = contribution(review, "TakeVerdictGiven", at) {
        put("takeNumber", number); put("verdict", if (correct) "CORRECT" else "INCORRECT")
        put("specialistId", uuid()); put("contributorId", user); put("note", "Nota privada")
    }

    fun close(result: String, count: Int, at: String = closed) = contribution(review, "ReviewClosed", at) {
        put("result", result); put("correctTakes", count); put("closedAt", at)
    }

    fun messages(correct: Int): List<Message> = listOf(userSnapshot(), announce(), take(1), take(2), take(3), submit()) +
        (1..3).map { verdict(it, it <= correct) } + close(if (correct == 3) "COMPLETE" else "PARTIAL", correct)

    private fun contribution(topic: String, type: String, at: String, fields: JsonObjectBuilder.() -> Unit = {}) =
        message(topic, id, type, at) { put("contributionId", id); fields() }

    private fun message(topic: String, key: String, type: String, at: String, fields: JsonObjectBuilder.() -> Unit) =
        Message(topic, key, Envelope(uuid(), type, 1, at, buildJsonObject(fields)))
}

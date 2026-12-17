package mx.edu.orizaba.nahuatlcorpus.corpus.api

import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.*
import mx.edu.orizaba.nahuatlcorpus.corpus.ports.CorpusStore
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.*
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/v1/corpus")
class CorpusController(private val store: CorpusStore) {
    @GetMapping("/entries")
    fun entries(request: HttpServletRequest): ResponseEntity<String> {
        request.accepts()
        val filter = request.entryFilter()
        val page = request.pageRequest()
        val result = store.list(filter, page)
        val resources = result.entries.map { (id, entry) -> resource("corpus-entries", id, entry) }
        val meta = page?.let {
            buildJsonObject {
                put("page", buildJsonObject {
                    put("number", page.number)
                    put("size", page.size)
                    put("total", result.total)
                    put("totalPages", if (result.total == 0L) 0L else (result.total - 1) / page.size + 1)
                })
            }
        }
        return json(JsonApiDocument(data = JsonApiJson.encodeToJsonElement(resources), meta = meta))
    }

    @GetMapping("/stats")
    fun stats(request: HttpServletRequest): ResponseEntity<String> {
        request.accepts()
        request.query()
        return json(document("corpus-stats", "corpus", store.stats()))
    }

    @PostMapping("/releases")
    fun freeze(request: HttpServletRequest): ResponseEntity<String> {
        val (requestedId, filter) = request.releaseRequest()
        val now = Instant.now()
        val id = requestedId ?: month.format(now)
        val release = store.freeze(id, filter, now.toString()) ?: reject(ErrorCode.RESOURCE_ALREADY_EXISTS)
        return json(document("releases", id, release), 201, "/api/v1/corpus/releases/$id")
    }

    @GetMapping("/releases/{id}")
    fun release(@PathVariable("id") id: String, request: HttpServletRequest): ResponseEntity<String> {
        request.accepts()
        request.query()
        return json(document("releases", id, store.release(id.releaseId()) ?: reject(ErrorCode.RESOURCE_NOT_FOUND)))
    }

    private fun json(document: JsonApiDocument, status: Int = 200, location: String? = null): ResponseEntity<String> =
        ResponseEntity.status(status).contentType(jsonApiMedia).header("Cache-Control", "no-store").header("Vary", "Accept")
            .apply { if (location != null) header("Location", location) }
            .body(JsonApiJson.encodeToString(document))

    private inline fun <reified T> document(type: String, id: String, value: T) =
        JsonApiDocument(data = JsonApiJson.encodeToJsonElement(resource(type, id, value)))

    private inline fun <reified T> resource(type: String, id: String, value: T) = ResourceObject(
        type = type, id = id, attributes = attributes.encodeToJsonElement(value).jsonObject,
    )

    private companion object {
        val month: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu.MM", Locale.ROOT).withZone(ZoneOffset.UTC)
        val attributes = Json { encodeDefaults = true }
    }
}

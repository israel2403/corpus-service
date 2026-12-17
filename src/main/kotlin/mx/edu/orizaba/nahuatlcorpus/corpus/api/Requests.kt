package mx.edu.orizaba.nahuatlcorpus.corpus.api

import jakarta.servlet.http.HttpServletRequest
import java.util.Collections
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.*
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.*
import org.springframework.http.MediaType

internal val jsonApiMedia = MediaType.parseMediaType(JSON_API_MEDIA_TYPE)
internal fun HttpServletRequest.accepts(target: MediaType = jsonApiMedia) {
    val header = Collections.list(getHeaders("Accept")).joinToString(",")
    if (header.isBlank()) return
    val ranges = try {
        MediaType.parseMediaTypes(header)
    } catch (_: IllegalArgumentException) {
        reject(ErrorCode.NOT_ACCEPTABLE)
    }
    val candidates = ranges.filter {
        it.includes(target) && it.parameters.keys.all { param -> param == "q" || (target == jsonApiMedia && param == "profile") }
    }
    if (target == jsonApiMedia && ranges.any { it.type == target.type && it.subtype == target.subtype } &&
        candidates.none { it.type == target.type && it.subtype == target.subtype }
    ) reject(ErrorCode.NOT_ACCEPTABLE)
    val preferred = candidates.maxWithOrNull(compareBy<MediaType> {
        if (it.isWildcardType) 0 else if (it.subtype == "*") 1 else if (it.isWildcardSubtype) 2 else 3
    }.thenBy { it.qualityValue })
    if (preferred == null || preferred.qualityValue <= 0) reject(ErrorCode.NOT_ACCEPTABLE)
}

internal fun HttpServletRequest.requireBodyType(expected: MediaType) {
    val type = try {
        MediaType.parseMediaType(contentType.orEmpty())
    } catch (_: IllegalArgumentException) {
        reject(ErrorCode.UNSUPPORTED_MEDIA_TYPE)
    }
    if (type.type != expected.type || type.subtype != expected.subtype ||
        type.parameters.keys.any { it != "profile" || expected != jsonApiMedia }
    ) reject(ErrorCode.UNSUPPORTED_MEDIA_TYPE)
}

internal fun HttpServletRequest.query(vararg allowed: String) {
    parameterMap.entries.forEach { (name, values) ->
        val safe = name.takeIf { it.matches(Regex("[a-zA-Z0-9_.\\[\\]-]{1,64}")) }
        if (name !in allowed) reject(ErrorCode.UNSUPPORTED_QUERY_PARAMETER, ErrorSource(parameter = safe))
        if (values.size != 1) reject(ErrorCode.INVALID_VALUE, ErrorSource(parameter = safe))
    }
}

internal fun HttpServletRequest.pageRequest(): PageRequest? {
    val number = getParameter("page[number]")
    val size = getParameter("page[size]")
    if (number == null && size == null) return null
    val parsedNumber = number?.toIntOrNull()?.takeIf { it >= 1 } ?: badParameter("page[number]")
    val parsedSize = size?.toIntOrNull()?.takeIf { it in 1..MAX_PAGE_SIZE } ?: badParameter("page[size]")
    return PageRequest(parsedNumber, parsedSize)
}

private const val MAX_PAGE_SIZE = 100

private val filterNames = setOf("variant", "category", "kind", "release")
private val releasePattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")

internal fun HttpServletRequest.entryFilter(): EntryFilter {
    query("page[number]", "page[size]", *filterNames.map { "filter[$it]" }.toTypedArray())
    return filters { name ->
        getParameter("filter[$name]")?.also {
            if (!validFilter(name, it)) badParameter("filter[$name]")
        }
    }
}

internal fun HttpServletRequest.releaseRequest(): Pair<String?, EntryFilter> {
    query()
    requireBodyType(jsonApiMedia)
    accepts()
    val bytes = inputStream.readNBytes(65_537)
    if (bytes.size > 65_536) reject(ErrorCode.REQUEST_TOO_LARGE)
    val element = try {
        JsonApiJson.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: SerializationException) {
        reject(ErrorCode.MALFORMED_JSON)
    } catch (_: java.nio.charset.CharacterCodingException) {
        reject(ErrorCode.MALFORMED_JSON)
    }
    if (element !is JsonObject || "errors" in element) invalid("")
    val document = try {
        JsonApiJson.decodeFromJsonElement<JsonApiDocument>(element)
    } catch (_: IllegalArgumentException) {
        invalid("")
    }
    if (document.included?.isNotEmpty() == true) invalid("/included")
    val data = document.data as? JsonObject ?: invalid("/data")
    val type = data["type"]?.stringValue() ?: invalid("/data/type")
    if (type != "releases") reject(ErrorCode.RESOURCE_TYPE_CONFLICT, ErrorSource(pointer = "/data/type"))
    if ("relationships" in data) reject(ErrorCode.UNSUPPORTED_FIELD, ErrorSource(pointer = "/data/relationships"))
    val id = data["id"]?.let {
        it.stringValue()?.takeIf(releasePattern::matches) ?: invalid("/data/id")
    }
    val attributes = data["attributes"]?.let { it as? JsonObject ?: invalid("/data/attributes") }
    if (attributes?.keys?.any { it != "filter" } == true)
        reject(ErrorCode.UNSUPPORTED_FIELD, ErrorSource(pointer = "/data/attributes"))
    val filter = attributes?.get("filter")?.let { it as? JsonObject ?: invalid("/data/attributes/filter") }
    if (filter?.keys?.any { it !in filterNames } == true)
        reject(ErrorCode.UNSUPPORTED_FIELD, ErrorSource(pointer = "/data/attributes/filter"))
    return id to filters { name ->
        filter?.get(name)?.let { field ->
            field.stringValue()?.takeIf { validFilter(name, it) }
                ?: reject(ErrorCode.INVALID_VALUE, ErrorSource(pointer = "/data/attributes/filter/$name"))
        }
    }
}

internal fun String.releaseId() = takeIf(releasePattern::matches) ?: reject(ErrorCode.RESOURCE_NOT_FOUND)

private fun filters(value: (String) -> String?) =
    EntryFilter(value("variant"), value("category"), value("kind"), value("release"))

private fun validFilter(name: String, value: String) = when (name) {
    "kind" -> ContributionKind.entries.any { it.name == value }
    "release" -> releasePattern.matches(value)
    else -> value.isNotBlank() && '\u0000' !in value
}

private fun JsonElement.stringValue() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun invalid(pointer: String): Nothing = reject(ErrorCode.INVALID_DOCUMENT, ErrorSource(pointer = pointer))
private fun badParameter(name: String): Nothing = reject(ErrorCode.INVALID_VALUE, ErrorSource(parameter = name))

package mx.edu.orizaba.nahuatlcorpus.corpus.integration

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.Date
import kotlin.test.*
import org.junit.jupiter.api.Test
import kotlinx.serialization.json.*
import mx.edu.orizaba.nahuatlcorpus.corpus.RecordingFixture
import mx.edu.orizaba.nahuatlcorpus.corpus.application.CorpusEvents
import mx.edu.orizaba.nahuatlcorpus.corpus.uuid
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JSON_API_MEDIA_TYPE
import org.junit.jupiter.api.AfterAll
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.mongodb.MongoDBContainer

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["corpus.kafka.enabled=false"])
class CorpusApiIT {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var events: CorpusEvents

    @Test
    fun jsonApiContractAndPermissions() {
        val first = RecordingFixture()
        val second = RecordingFixture(code = 46, user = first.user)
        val third = RecordingFixture(code = 47, kind = "PHRASE", variant = "other")
        (first.messages(1) + second.messages(2) + third.messages(3)).forEach { it.sendTo(events) }

        val specialist = token("SPECIALIST")
        val admin = token("ADMIN")
        val contributor = token("CONTRIBUTOR")
        val entries = "/entries"
        val page = "?filter%5Bkind%5D=WORD&page%5Bnumber%5D=2&page%5Bsize%5D=1"
        val releases = "/releases"
        val release = """{"data":{"type":"releases","id":"fixture","attributes":{"filter":{"kind":"WORD"}}}}"""

        expectError(request("GET", entries), ErrorCode.AUTHENTICATION_REQUIRED)
        expectError(request("GET", entries, "invalid"), ErrorCode.AUTHENTICATION_REQUIRED)
        expectError(request("GET", entries, contributor), ErrorCode.INSUFFICIENT_ROLE)
        expectError(request("GET", entries + "?page%5Bsize%5D=1", specialist), ErrorCode.INVALID_VALUE)
        expectError(request("GET", entries + "?page%5Bnumber%5D=1&page%5Bsize%5D=101", specialist), ErrorCode.INVALID_VALUE)
        expectError(request("GET", entries + "?filter%5Bkind%5D=BROKEN", specialist), ErrorCode.INVALID_VALUE)
        expectError(request("GET", entries + "?q=word", specialist), ErrorCode.UNSUPPORTED_QUERY_PARAMETER)
        expectError(request("GET", entries, specialist, accept = "text/plain"), ErrorCode.NOT_ACCEPTABLE)
        val response = request("GET", entries + page, specialist)
        val body = response.document(200)
        assertEquals(setOf("number", "size", "total", "totalPages"), body.getValue("meta").jsonObject.getValue("page").jsonObject.keys)
        assertEquals("""{"number":2,"size":1,"total":2,"totalPages":2}""",
            body.getValue("meta").jsonObject.getValue("page").toString())
        assertEquals(maxOf(first.id, second.id), body.getValue("data").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content)
        assertFalse(first.user in response.body())
        assertFalse("Nombre privado" in response.body())
        val all = request("GET", entries, admin).document(200)
        assertNull(all["meta"])
        assertEquals(3, all.getValue("data").jsonArray.size)

        val stats = request("GET", "/stats", specialist).document(200).attributes()
        assertEquals(6, stats.getValue("totals").jsonObject.getValue("takes").jsonPrimitive.int)
        expectError(request("GET", "$releases/missing", specialist), ErrorCode.RESOURCE_NOT_FOUND)
        expectError(request("POST", releases, specialist, release), ErrorCode.INSUFFICIENT_ROLE)
        expectError(request("POST", releases, admin, "{"), ErrorCode.MALFORMED_JSON)
        expectError(request("POST", releases, admin, """{"data":[]}"""), ErrorCode.INVALID_DOCUMENT)
        expectError(request("POST", releases, admin, release, contentType = "application/json"), ErrorCode.UNSUPPORTED_MEDIA_TYPE)
        val created = request("POST", releases, admin, release)
        val frozen = created.document(201).attributes()
        assertEquals("/api/v1/corpus/releases/fixture", created.headers().firstValue("Location").orElseThrow())
        assertEquals(2, frozen.getValue("entryCount").jsonPrimitive.int)
        assertEquals(JsonNull, frozen["manifestUri"])
        assertEquals(frozen, request("GET", "$releases/fixture", specialist).document(200).attributes())
        expectError(request("POST", releases, admin, release), ErrorCode.RESOURCE_ALREADY_EXISTS)
        val filtered = request("GET", "$entries?filter%5Brelease%5D=fixture", specialist).document(200)
        assertEquals(2, filtered.getValue("data").jsonArray.size)
    }

    private fun request(
        method: String, path: String, token: String? = null, body: String? = null,
        accept: String = JSON_API_MEDIA_TYPE, contentType: String = JSON_API_MEDIA_TYPE,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://localhost:$port/api/v1/corpus$path")).header("Accept", accept)
        token?.let { builder.header("Authorization", "Bearer $it") }
        body?.let { builder.header("Content-Type", contentType) }
        return HttpClient.newHttpClient().use {
            it.send(builder.method(method, body?.let(HttpRequest.BodyPublishers::ofString)
                ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
        }
    }

    private fun HttpResponse<String>.document(status: Int): JsonObject {
        assertEquals(status, statusCode())
        assertEquals(JSON_API_MEDIA_TYPE, headers().firstValue("Content-Type").orElse("").substringBefore(';'))
        return Json.parseToJsonElement(body()).jsonObject
    }

    private fun JsonObject.attributes() = getValue("data").jsonObject.getValue("attributes").jsonObject

    private fun expectError(response: HttpResponse<String>, code: ErrorCode) {
        val error = response.document(code.httpStatus).getValue("errors").jsonArray.single().jsonObject
        assertEquals(code.name, error.getValue("code").jsonPrimitive.content)
    }

    companion object {
        // CI hosts run the kernel in FIPS mode; Ubuntu's OpenSSL in the image then aborts mongod
        // (the cluster's StatefulSet sets the same variable).
        @Container @JvmField val mongo = MongoDBContainer("mongo:8.0.40-noble").withReplicaSet()
            .withEnv("OPENSSL_FORCE_FIPS_MODE", "0")
        private val signing = ECKeyGenerator(Curve.P_384).keyID("test-key").generate()
        private val jwks = WireMockServer(WireMockConfiguration.options().dynamicPort())

        @JvmStatic @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            jwks.start()
            jwks.stubFor(get(urlEqualTo("/jwks")).willReturn(okJson(JWKSet(signing.toPublicJWK()).toString())))
            registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri") { "${jwks.baseUrl()}/jwks" }
            registry.add("spring.mongodb.uri") { mongo.getReplicaSetUrl("corpus") }
        }

        @JvmStatic @AfterAll
        fun close() = jwks.stop()

        private fun token(role: String): String {
            val claims = JWTClaimsSet.Builder().subject(uuid()).issuer("nahuatl-corpus").audience("nahuatl-corpus")
                .expirationTime(Date.from(Instant.now().plusSeconds(300))).claim("roles", listOf(role)).build()
            return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES384).keyID(signing.keyID).build(), claims)
                .apply { sign(ECDSASigner(signing)) }.serialize()
        }
    }
}

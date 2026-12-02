package veeci.practicing.rts.simulator.fleet

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import veeci.practicing.rts.simulator.STAGING_TOKEN_HEADER

class DevTokensTest {
    private val sent = mutableListOf<Pair<String, String?>>()
    private val http =
        HttpClient(
            MockEngine { request ->
                sent += request.url.encodedPath to request.headers[STAGING_TOKEN_HEADER]
                respond(
                    """{"token":"t1","ticket":"k1"}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )

    @Test
    fun `the staging token goes only to the dev token endpoint`() {
        runBlocking {
            val tokens = DevTokens(http, "https://staging", stagingToken = "s3cret")
            tokens.issue("DRIVER", "sim-driver-001", "u1") shouldBe "t1"
            tokens.ticket("t1") shouldBe "k1"
            DevTokens(http, "http://localhost:8080", stagingToken = null).issue("DRIVER", "sim-driver-001", "u1")

            sent shouldBe
                listOf(
                    "/api/v1/dev/tokens" to "s3cret",
                    "/api/v1/admin/ws-tickets" to null,
                    "/api/v1/dev/tokens" to null,
                )
        }
    }
}

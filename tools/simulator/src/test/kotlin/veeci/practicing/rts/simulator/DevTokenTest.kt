package veeci.practicing.rts.simulator

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class DevTokenTest {
    private val sent = mutableListOf<String?>()
    private val http =
        HttpClient(
            MockEngine { request ->
                sent += request.headers[STAGING_TOKEN_HEADER]
                respond(
                    """{"userId":"u1","token":"t1"}""",
                    HttpStatusCode.Created,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )

    @Test
    fun `a staging token goes in the gate's header, and no token sends no header`() {
        runBlocking {
            devToken(http, "https://staging", "DRIVER", null, stagingToken = "s3cret") shouldBe ("u1" to "t1")
            devToken(http, "http://localhost:8080", "DRIVER", null, stagingToken = null)
            devToken(http, "http://localhost:8080", "DRIVER", null, stagingToken = "")

            sent shouldBe listOf("s3cret", null, null)
        }
    }
}

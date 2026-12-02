package veeci.practicing.rts.identity

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers
import veeci.practicing.rts.platform.config.OidcConfig
import veeci.practicing.rts.platform.security.ProviderTokens
import veeci.practicing.rts.protocol.ClientMessage
import veeci.practicing.rts.protocol.Hello
import veeci.practicing.rts.protocol.ProtocolJson
import veeci.practicing.rts.protocol.WsCloseCodes
import veeci.practicing.rts.testing.SocketTestApp
import veeci.practicing.rts.testing.TestProvider
import veeci.practicing.rts.testing.socketApp
import java.time.Clock
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * Drivers and guests who log in through the identity provider get the server's own `users` row on their first request,
 * so staff can manage a Keycloak driver like a dev-token one. Without the row, disabling the driver would answer 404.
 */
@Testcontainers(disabledWithoutDocker = true)
class ProviderUsersIT {
    private val provider = TestProvider()
    private val subject = TestProvider.newSubject()

    /** The server's id for [subject], computed as the server does. */
    private val driverId =
        ProviderTokens(OidcConfig(issuer = provider.issuer), Clock.systemUTC(), 30.seconds)
            .userIdOf(subject)
            .value
            .toString()

    @AfterEach
    fun stopProvider() = provider.close()

    private fun app(block: suspend SocketTestApp.() -> Unit) = socketApp(env = provider.env, block = block)

    @Test
    fun `a provider driver's first request stores the user, so an admin can disable and enable them`() =
        app {
            val driver = provider.driver(subject)
            connectOnce(driver) shouldBe null // welcomed; the upgrade request stored the row

            change("disable", """{"reason":"Left the company"}""").apply {
                status shouldBe HttpStatusCode.OK
                bodyAsText() shouldContain "\"displayName\":\"tester\"" // preferred_username in the token
            }
            connectOnce(driver)?.code shouldBe WsCloseCodes.FORBIDDEN_ROLE

            // Later requests find the row and change nothing: the account stays disabled until an admin enables it.
            client.get(TRIPS) { bearerAuth(driver) }.status shouldBe HttpStatusCode.OK
            connectOnce(driver)?.code shouldBe WsCloseCodes.FORBIDDEN_ROLE

            change("enable", """{"reason":"Back"}""").status shouldBe HttpStatusCode.OK
            connectOnce(driver) shouldBe null
        }

    @Test
    fun `a guest whom staff later make a driver becomes a driver in the users table too`() =
        app {
            client.get("/api/v1/me/trips") { bearerAuth(provider.guest(subject)) }.status shouldBe HttpStatusCode.OK
            change("disable", """{"reason":"x"}""").status shouldBe HttpStatusCode.NotFound // a guest is no driver

            client.get(TRIPS) { bearerAuth(provider.driver(subject)) }.status shouldBe HttpStatusCode.OK

            change("disable", """{"reason":"x"}""").status shouldBe HttpStatusCode.OK
        }

    private suspend fun SocketTestApp.change(
        action: String,
        body: String,
    ): HttpResponse =
        client.post("/api/v1/admin/drivers/$driverId/$action") {
            bearerAuth(provider.admin())
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    /** Opens the driver socket and says hello: the close reason when the server closes it, null when it answers. */
    private suspend fun SocketTestApp.connectOnce(token: String): CloseReason? {
        var result: CloseReason? = null
        createClient { install(WebSockets) }.webSocket("/ws/v1/driver", request = { bearerAuth(token) }) {
            val hello =
                Hello(
                    protocolVersion = 1,
                    deviceId = "phone-1",
                    sessionId = UUID.randomUUID().toString(),
                    lastAckedSeq = null,
                    sdkVersion = "0.9.0",
                )
            send(Frame.Text(ProtocolJson.encodeToString(ClientMessage.serializer(), hello)))
            val frame = withTimeout(5.seconds) { incoming.receiveCatching().getOrNull() }
            result = if (frame is Frame.Text) null else closeReason.await()
        }
        return result
    }

    private companion object {
        const val TRIPS = "/api/v1/trips"
    }
}

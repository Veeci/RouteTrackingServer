package veeci.practicing.rts.platform.observability

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.junit.jupiter.api.Test

/** `/metrics` stays off the public Funnel URL and answers everywhere else (staging follow-up of T1b.4). */
class MetricsTest {
    @Test
    fun `a request through Funnel gets 404`() =
        testApplication {
            application { configureMetrics(PrometheusMeterRegistry(PrometheusConfig.DEFAULT)) }

            val response = client.get("/metrics") { header(FUNNEL_REQUEST_HEADER, "?1") }

            response.status shouldBe HttpStatusCode.NotFound
            response.bodyAsText() shouldBe ""
        }

    @Test
    fun `a request without the Funnel header gets the metrics`() =
        testApplication {
            application { configureMetrics(PrometheusMeterRegistry(PrometheusConfig.DEFAULT)) }

            val response = client.get("/metrics")

            response.status shouldBe HttpStatusCode.OK
            response.bodyAsText() shouldContain "jvm_memory_used_bytes"
        }
}

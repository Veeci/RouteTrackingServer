package veeci.practicing.rts.platform.http

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Which peers may set the client address with X-Forwarded-For (phase 1.5, T1b.4). */
class ForwardedHeadersTest {
    @ParameterizedTest
    @ValueSource(strings = ["127.0.0.1", "127.8.9.10", "::1", "0:0:0:0:0:0:0:1", "localhost"])
    fun `a peer on loopback is a trusted proxy`(address: String) {
        isLocalPeer(address) shouldBe true
    }

    @ParameterizedTest
    @ValueSource(strings = ["172.18.0.1", "10.0.0.2", "192.168.1.20"])
    fun `a peer on a private address is a trusted proxy, as Funnel through the Docker bridge`(address: String) {
        isLocalPeer(address) shouldBe true
    }

    @ParameterizedTest
    @ValueSource(strings = ["203.0.113.7", "8.8.8.8", "fe80::1", "example.com", "beef.cafe", "", "unknown"])
    fun `any other peer is not, and a host name is never looked up`(address: String) {
        isLocalPeer(address) shouldBe false
    }
}

package dev.pexisgle.anmm

import dev.pexisgle.anmm.network.sameServer
import dev.pexisgle.anmm.network.serverUrl
import org.junit.Assert.*
import org.junit.Test

class ServerUrlTest {
    @Test
    fun normalizesOriginsAndKeepsNonDefaultPorts() {
        assertEquals("https://example.com", serverUrl(" HTTPS://EXAMPLE.com:443/ "))
        assertEquals("https://test.example.com:8443", serverUrl("https://test.example.com:8443"))
        assertEquals("https://[::1]:8443", serverUrl("https://[::1]:8443/"))
    }

    @Test
    fun rejectsCredentialsPathsInsecureAndAmbiguousUrls() {
        for (value in
            listOf(
                "",
                "http://example.com",
                "https://user:password@example.com",
                "https://example.com/api",
                "https://example.com/mcp",
                "https://example.com?token=secret",
                "https://example.com#fragment",
                "https://example.com:0",
                "https://example.com:65536",
                "https://example.com\\evil",
                "https://example.com/\n/path",
                "https:///missing",
                "https://exam ple.com",
            )) {
            assertNull(value, serverUrl(value))
        }
    }

    @Test
    fun callbacksMustMatchSchemeHostAndPort() {
        assertTrue(
            sameServer("https://EXAMPLE.com:443/app/login?ticket=test", "https://example.com")
        )
        assertTrue(
            sameServer(
                "https://example.com:8443/app/connect?request=test",
                "https://example.com:8443",
            )
        )
        for (value in
            listOf(
                "http://example.com/app/login",
                "https://example.com.evil.test/app/login",
                "https://example.com:8443/app/login",
                "https://user@example.com/app/login",
            )) {
            assertFalse(value, sameServer(value, "https://example.com"))
        }
    }
}

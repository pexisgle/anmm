package dev.pexisgle.anmm

import dev.pexisgle.anmm.network.authLink
import java.net.URLEncoder
import org.junit.Assert.*
import org.junit.Test

class AuthLinkTest {
    private val origin = "https://self-host.example:8443"
    private val applicationId = "dev.pexisgle.anmm"
    private val token = "a".repeat(43)
    private val encodedOrigin = URLEncoder.encode(origin, "UTF-8")

    @Test
    fun selfHostedLoginAndApprovalUseTheSelectedOrigin() {
        for ((action, parameter) in listOf("login" to "ticket", "connect" to "request")) {
            val link =
                "$applicationId://callback/app/$action?origin=$encodedOrigin&$parameter=$token"
            assertEquals(action to token, authLink(link, origin, applicationId))
            assertNull(authLink(link, "https://self-host.example", applicationId))
            assertNull(authLink(link, "https://other.example:8443", applicationId))
            assertNull(authLink(link, origin, "$applicationId.debug"))
        }
    }

    @Test
    fun verifiedHttpsLinksRemainSupported() {
        assertEquals(
            "login" to token,
            authLink("$origin/app/login?ticket=$token", origin, applicationId),
        )
        assertEquals(
            "connect" to token,
            authLink("$origin/app/connect?request=$token", origin, applicationId),
        )
        assertNull(authLink("https://other.example/app/login?ticket=$token", origin, applicationId))
        assertNull(
            authLink("http://self-host.example:8443/app/login?ticket=$token", origin, applicationId)
        )
    }

    @Test
    fun debugBuildsUseTheirOwnPackageScheme() {
        val debugId = "$applicationId.debug"
        val link = "$debugId://callback/app/login?origin=$encodedOrigin&ticket=$token"
        assertEquals("login" to token, authLink(link, origin, debugId))
        assertNull(authLink(link, origin, applicationId))
    }

    @Test
    fun malformedAmbiguousAndUnboundCallbacksAreRejected() {
        val start = "$applicationId://callback/app/login"
        val query = "origin=$encodedOrigin&ticket=$token"
        for (value in
            listOf(
                "anmm://login?ticket=$token",
                "$start?ticket=$token",
                "$start?$query&origin=$encodedOrigin",
                "$start?$query&ticket=$token",
                "$start?$query&%74icket=$token",
                "$start?$query&unexpected=value",
                "$start?$query#fragment",
                "$start?origin=http%3A%2F%2Fself-host.example%3A8443&ticket=$token",
                "$start?origin=$encodedOrigin%2Fevil&ticket=$token",
                "$start?origin=https%3A%2F%2Fuser%40self-host.example%3A8443&ticket=$token",
                "$start?origin=$encodedOrigin%3Fquery%3Dx&ticket=$token",
                "$start?origin=$encodedOrigin%23fragment&ticket=$token",
                "$start?origin=$encodedOrigin&ticket=short",
                "$start?origin=$encodedOrigin&request=$token",
                "$applicationId://callback.evil/app/login?$query",
                "$applicationId://user@callback/app/login?$query",
                "$applicationId://callback:443/app/login?$query",
                "$applicationId://callback/app/unknown?$query",
                "$applicationId://callback/app/%6cogin?$query",
                "$start?origin=%zz&ticket=$token",
                "$start?$query&",
                "$origin/app/login?ticket=$token&ticket=$token",
                "$origin/app/login?ticket=$token#fragment",
            )) {
            assertNull(value, authLink(value, origin, applicationId))
        }
    }
}

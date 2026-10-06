package dev.pexisgle.anmm.network

import dev.pexisgle.anmm.BuildConfig
import dev.pexisgle.anmm.crypto.VaultState
import java.net.URI
import java.util.Locale

/** Accept an HTTPS origin, never a URL containing credentials or an API path. */
fun serverUrl(value: String): String? =
    runCatching {
            val text = value.trim()
            require(text.length in 1..2048 && text.none { it.isWhitespace() || it.isISOControl() })
            val uri = URI(text).parseServerAuthority()
            require(
                uri.scheme.equals("https", ignoreCase = true) &&
                    uri.host != null &&
                    uri.rawUserInfo == null
            )
            require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")
            require(
                uri.rawQuery == null &&
                    uri.rawFragment == null &&
                    (uri.port == -1 || uri.port in 1..65535)
            )
            val host = uri.host.lowercase(Locale.ROOT)
            "https://$host${if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"}"
        }
        .getOrNull()

fun serverOrigin(state: VaultState): String =
    serverUrl(state.serverOrigin ?: BuildConfig.SERVER_ORIGIN) ?: error("invalid_server_url")

fun sameServer(url: String, origin: String): Boolean =
    runCatching {
            val uri = URI(url).parseServerAuthority()
            uri.rawUserInfo == null && serverUrl("${uri.scheme}://${uri.rawAuthority}") == origin
        }
        .getOrDefault(false)

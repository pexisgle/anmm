package dev.pexisgle.anmm.network

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** Links identify a pending action; they never select a server or supply credentials. */
fun authLink(value: String, origin: String, applicationId: String): Pair<String, String>? =
    runCatching {
            require(value.length in 1..4096)
            val uri = URI(value).parseServerAuthority()
            require(uri.rawUserInfo == null && uri.rawFragment == null)
            val action =
                when (uri.rawPath) {
                    "/app/login" -> "login"
                    "/app/connect" -> "connect"
                    else -> error("invalid_action")
                }
            val parameter = if (action == "login") "ticket" else "request"
            val entries =
                checkNotNull(uri.rawQuery).split('&').map {
                    val parts = it.split('=', limit = 2)
                    require(parts.size == 2)
                    parts.map { part -> URLDecoder.decode(part, StandardCharsets.UTF_8.name()) }
                }
            require(entries.map { it[0] }.distinct().size == entries.size)
            val query = entries.associate { it[0] to it[1] }
            if (uri.scheme == applicationId) {
                require(uri.rawAuthority == "callback")
                require(query.keys == setOf("origin", parameter))
                require(serverUrl(checkNotNull(query["origin"])) == origin)
            } else {
                require(sameServer(value, origin))
                require(query.keys == setOf(parameter))
            }
            val token = checkNotNull(query[parameter])
            require(Regex("[A-Za-z0-9_-]{43}").matches(token))
            action to token
        }
        .getOrNull()

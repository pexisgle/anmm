package dev.pexisgle.anmm.network

import java.net.URI

/** Only web links; never interpret application schemes or embedded credentials. */
fun taskLink(value: String): String? {
    if (
        value.isEmpty() ||
            value.length > 2048 ||
            value.any { it.isWhitespace() || it.code <= 32 || it.code == 127 || it == '\\' }
    ) {
        return null
    }
    return runCatching {
            val uri = URI(value)
            value.takeIf {
                uri.scheme?.lowercase() in listOf("http", "https") &&
                    !uri.host.isNullOrBlank() &&
                    uri.rawUserInfo == null &&
                    uri.port in -1..65535
            }
        }
        .getOrNull()
}

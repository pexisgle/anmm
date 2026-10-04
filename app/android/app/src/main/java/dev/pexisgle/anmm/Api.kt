package dev.pexisgle.anmm

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import kotlinx.serialization.json.*

class Api(private val vault: KeyVault, engine: HttpClientEngine = CIO.create()) : AutoCloseable {
    val client = HttpClient(engine) { followRedirects=false; install(HttpTimeout) { requestTimeoutMillis = 30000; connectTimeoutMillis = 10000 }; install(WebSockets) }
    val origin get() = serverOrigin(vault.read())
    suspend fun request(path: String, body: JsonObject? = null, authenticated: Boolean = true, pending: Boolean = false): JsonObject {
        require(path.startsWith("/api/v1/"))
        val state=vault.read(); val endpoint=serverOrigin(state)
        if(authenticated) check(if(pending) state.protocolVersion==1 && !state.active && state.deviceToken!=null && state.enrollmentId!=null && state.credentialOrigin==endpoint else vault.ready(state)) { "login_and_key_required" }
        if(pending) require(path=="/api/v1/enrollment" || path.startsWith("/api/v1/enrollment/"))
        val response = client.request("$endpoint$path") {
            method = if (body == null) HttpMethod.Get else HttpMethod.Post
            if (authenticated) header(HttpHeaders.Authorization, "Bearer ${state.deviceToken}")
            if (body != null) { contentType(ContentType.Application.Json); setBody(body.toString()) }
        }
        if(response.status.value in 300..399) throw ApiError(response.status.value,"server_redirect_refused")
        val result = runCatching { KeyCrypto.json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrElse {
            if(!response.status.isSuccess()) throw ApiError(response.status.value,"request_failed")
            throw IllegalStateException("invalid_server_response")
        }
        if (!response.status.isSuccess()) throw ApiError(response.status.value, result["error"]?.jsonPrimitive?.content ?: "request_failed")
        return result
    }
    override fun close() = client.close()
}
class ApiError(val status: Int, val code: String) : IllegalStateException(code)
fun JsonObject.string(name: String): String = this[name]?.jsonPrimitive?.contentOrNull ?: ""
fun JsonObject.long(name: String): Long = this[name]?.jsonPrimitive?.longOrNull ?: 0
fun JsonObject.bool(name: String): Boolean = this[name]?.jsonPrimitive?.booleanOrNull ?: false
fun JsonObject.with(vararg fields: Pair<String, JsonElement>): JsonObject = JsonObject(this + fields)
fun nowFields() = mapOf("created_at" to JsonPrimitive(System.currentTimeMillis()), "updated_at" to JsonPrimitive(System.currentTimeMillis()), "deleted_at" to JsonNull)

package dev.pexisgle.anmm.network

import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.generated.apis.AnmmApi
import dev.pexisgle.anmm.generated.apis.PendingApi
import dev.pexisgle.anmm.generated.infrastructure.HttpResponse
import dev.pexisgle.anmm.generated.models.Error as ApiErrorResponse
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class Api(
    private val vault: KeyVault,
    engine: HttpClientEngine? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable {
    @PublishedApi
    internal val wireJson =
        Json(KeyCrypto.json) {
            encodeDefaults = true
            explicitNulls = false
        }
    private val configuration: HttpClientConfig<*>.() -> Unit = {
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = 30000
            connectTimeoutMillis = 10000
        }
        install(ContentNegotiation) { json(wireJson) }
        HttpResponseValidator {
            validateResponse { response ->
                if (response.status.value in 300..399) {
                    throw ApiError(response.status.value, "server_redirect_refused")
                }
                if (!response.status.isSuccess()) {
                    val error =
                        runCatching { response.body<ApiErrorResponse>().error }
                            .getOrElse {
                                if (it is CancellationException) throw it
                                null
                            }
                    throw ApiError(response.status.value, error ?: "request_failed")
                }
            }
        }
    }

    // A supplied engine remains caller-owned; Ktor owns the default CIO engine.
    val client =
        if (engine == null) HttpClient(CIO, configuration) else HttpClient(engine, configuration)

    suspend fun origin() = serverOrigin(vault.read())

    suspend fun <T : Any> call(
        authenticated: Boolean = true,
        operation: suspend AnmmApi.() -> HttpResponse<T>,
    ): T =
        request(authenticated, pending = false) { endpoint, token ->
            AnmmApi(endpoint, client).apply { if (token != null) setBearerToken(token) }.operation()
        }

    suspend fun <T : Any> pending(operation: suspend PendingApi.() -> HttpResponse<T>): T =
        request(authenticated = true, pending = true) { endpoint, token ->
            PendingApi(endpoint, client).apply { setBearerToken(checkNotNull(token)) }.operation()
        }

    private suspend fun <T : Any> request(
        authenticated: Boolean,
        pending: Boolean,
        operation: suspend (String, String?) -> HttpResponse<T>,
    ): T =
        withContext(ioDispatcher) {
            val state = vault.read()
            val endpoint = serverOrigin(state)
            if (authenticated) {
                check(
                    if (pending) {
                        state.protocolVersion == 1 &&
                            !state.active &&
                            state.deviceToken != null &&
                            state.enrollmentId != null &&
                            state.credentialOrigin == endpoint
                    } else {
                        vault.ready(state)
                    }
                ) {
                    "login_and_key_required"
                }
            }
            val response = operation(endpoint, state.deviceToken.takeIf { authenticated })
            runCatching { response.body() }
                .getOrElse {
                    if (it is CancellationException) throw it
                    throw IllegalStateException("invalid_server_response")
                }
        }

    override fun close() = client.close()
}

class ApiError(val status: Int, val code: String) : IllegalStateException(code)

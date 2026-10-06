package dev.pexisgle.anmm.auth

import android.net.Uri
import dev.pexisgle.anmm.AnmmApplication
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.PairingCode
import dev.pexisgle.anmm.crypto.forAccount
import dev.pexisgle.anmm.generated.models.Activate
import dev.pexisgle.anmm.generated.models.ApproveEnrollment
import dev.pexisgle.anmm.generated.models.Enroll
import dev.pexisgle.anmm.generated.models.Enrollment
import dev.pexisgle.anmm.network.ApiError
import dev.pexisgle.anmm.network.sameServer
import dev.pexisgle.anmm.network.serverOrigin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Google proves account identity; a separate signing proof activates data access. */
class AuthController(
    private val app: AnmmApplication,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun startUrl(): Uri =
        withContext(ioDispatcher) {
            check(!app.vault.ready()) { "sign_out_before_login" }
            val verifier = KeyCrypto.encode(KeyCrypto.bytes())
            val state =
                app.vault.update {
                    it.copy(
                        pendingVerifier = verifier,
                        pendingAt = System.currentTimeMillis(),
                        pendingOrigin = serverOrigin(it),
                    )
                }
            Uri.parse(state.pendingOrigin + "/auth/google/start")
                .buildUpon()
                .appendQueryParameter("challenge", KeyCrypto.hash(verifier))
                .build()
        }

    suspend fun action(uri: Uri): Pair<String, String>? {
        val trusted =
            sameServer(uri.toString(), app.api.origin()) &&
                uri.path in listOf("/app/login", "/app/connect")
        if (!trusted) return null
        val action = if (uri.path == "/app/login") "login" else "connect"
        val token =
            uri.getQueryParameter(if (action == "login") "ticket" else "request") ?: return null
        if (!Regex("[A-Za-z0-9_-]{43}").matches(token)) return null
        return action to token
    }

    suspend fun login(ticket: String): Unit =
        withContext(ioDispatcher) {
            app.sync.exclusive {
                val state = app.vault.read()
                check(
                    state.pendingVerifier != null &&
                        state.pendingOrigin == serverOrigin(state) &&
                        System.currentTimeMillis() - state.pendingAt in 0..300000
                ) {
                    "login_expired"
                }
                val result =
                    app.api.call(authenticated = false) {
                        enroll(Enroll(ticket, checkNotNull(state.pendingVerifier)))
                    }
                check(result.ownerId.isNotBlank() && result.deviceToken.isNotBlank()) {
                    "invalid_server_response"
                }
                app.vault.update {
                    it.forAccount(result.ownerId, serverOrigin(state))
                        .copy(
                            protocolVersion = 1,
                            ownerId = result.ownerId,
                            deviceId = result.deviceId,
                            deviceToken = result.deviceToken,
                            credentialOrigin = serverOrigin(state),
                            active = false,
                            enrollmentId = result.requestId,
                            enrollmentExpires = result.expiresAt,
                            expectedKeyId = result.keyId?.takeIf { value -> value.isNotBlank() },
                            pendingVerifier = null,
                            pendingOrigin = null,
                            pendingAt = 0,
                            pairingSecret = null,
                        )
                }
            }
            resumeEnrollment()
            Unit
        }

    suspend fun snapshot(): Enrollment = app.api.pending { getEnrollment() }

    suspend fun initialize(): Unit =
        withContext(ioDispatcher) {
            app.sync.exclusive {
                val details = snapshot()
                check(details.setupRequired) { "account_already_initialized" }
                if (app.vault.read().masterKey == null) app.vault.generate()
                finish(details, true)
            }
            activated()
        }

    suspend fun resumeEnrollment(): Boolean =
        withContext(ioDispatcher) {
            val complete =
                app.sync.exclusive {
                    val state = app.vault.read()
                    if (state.deviceToken == null || state.active) return@exclusive state.active
                    val details = snapshot()
                    if (
                        details.state != "active" &&
                            state.enrollmentExpires <= System.currentTimeMillis()
                    ) {
                        app.vault.update { it.copy(pairingSecret = null) }
                        throw IllegalStateException("enrollment_expired")
                    }
                    if (details.setupRequired) return@exclusive false
                    val keyId = details.keyId.orEmpty()
                    val publicKey = details.signingPublic.orEmpty()
                    check(keyId.isNotBlank() && publicKey.isNotBlank()) {
                        "invalid_server_response"
                    }
                    app.vault.update { it.copy(expectedKeyId = keyId) }
                    if (state.pairingSecret != null && !details.ciphertext.isNullOrBlank()) {
                        val bundle =
                            KeyCrypto.openPairing(pairingCode(), checkNotNull(details.ciphertext))
                        check(
                            bundle.signingPublic == publicKey &&
                                KeyCrypto.hash(KeyCrypto.masterKey(bundle.key)) == keyId
                        ) {
                            "key_mismatch"
                        }
                        app.vault.importBundle(bundle)
                    }
                    val loaded = app.vault.read()
                    if (loaded.masterKey == null || loaded.signingPrivate == null) {
                        return@exclusive false
                    }
                    val bundle = app.vault.bundle()
                    check(
                        bundle.ownerId == loaded.ownerId &&
                            bundle.origin == serverOrigin(loaded) &&
                            bundle.signingPublic == publicKey &&
                            KeyCrypto.hash(KeyCrypto.masterKey(bundle.key)) == keyId
                    ) {
                        "key_mismatch"
                    }
                    if (details.state == "active") {
                        commit(details.ownerId, details.deviceId, details.keyId)
                    } else {
                        finish(details, false)
                    }
                    true
                }
            if (complete) activated()
            complete
        }

    private suspend fun finish(details: Enrollment, initialize: Boolean) {
        val state = app.vault.read()
        val bundle = app.vault.bundle()
        check(bundle.ownerId == state.ownerId && bundle.origin == app.api.origin()) {
            "key_mismatch"
        }
        val keyId = KeyCrypto.hash(KeyCrypto.masterKey(bundle.key))
        val signature =
            KeyCrypto.sign(
                bundle.signingPrivate,
                details.signingMessage + ":" + keyId + ":" + bundle.signingPublic,
            )
        val result =
            app.api.pending {
                val input = Activate(keyId, bundle.signingPublic, signature)
                if (initialize) initializeEnrollment(input) else completeEnrollment(input)
            }
        check(result.keyId == keyId) { "key_mismatch" }
        commit(result.ownerId, result.deviceId, result.keyId)
    }

    private suspend fun commit(ownerId: String, deviceId: String, keyId: String?) {
        val state = app.vault.read()
        check(ownerId == state.ownerId && deviceId == state.deviceId) {
            "invalid_server_response"
        }
        app.vault.update {
            it.copy(
                active = true,
                expectedKeyId = keyId,
                enrollmentId = null,
                enrollmentExpires = 0,
                pairingSecret = null,
            )
        }
        check(app.vault.ready())
        app.session.value = true
    }

    private suspend fun activated() {
        val state = app.vault.read()
        if (!app.vault.ready()) return
        if (app.repository.dao.get("device:" + state.deviceId) == null) {
            app.repository.edit(
                "device",
                state.deviceId!!,
                buildJsonObject { put("name", android.os.Build.MODEL) },
            )
        }
        app.scheduler.schedule()
    }

    suspend fun pairingCode(): PairingCode {
        val state = app.vault.read()
        check(
            !state.active &&
                state.deviceId != null &&
                state.ownerId != null &&
                state.enrollmentId != null
        ) {
            "login_required"
        }
        check(state.enrollmentExpires > System.currentTimeMillis()) { "enrollment_expired" }
        val updated =
            if (state.pairingSecret == null) {
                app.vault.update { it.copy(pairingSecret = KeyCrypto.encode(KeyCrypto.bytes())) }
            } else {
                state
            }
        return KeyCrypto.validatePairing(
            PairingCode(
                ownerId = updated.ownerId!!,
                origin = serverOrigin(updated),
                deviceId = updated.deviceId!!,
                requestId = updated.enrollmentId!!,
                secret = updated.pairingSecret!!,
                expiresAt = updated.enrollmentExpires,
            ),
            updated.ownerId,
            serverOrigin(updated),
        )
    }

    suspend fun parsePairing(value: String): PairingCode {
        require(value.toByteArray().size <= 4096) { "invalid_pairing_code" }
        val state = app.vault.read()
        check(app.vault.ready(state)) { "login_and_key_required" }
        return KeyCrypto.validatePairing(
            KeyCrypto.json.decodeFromString<PairingCode>(value),
            state.ownerId!!,
            serverOrigin(state),
        )
    }

    suspend fun approvePairing(code: PairingCode): Unit =
        withContext(ioDispatcher) {
            val state = app.vault.read()
            check(app.vault.ready(state)) { "login_and_key_required" }
            KeyCrypto.validatePairing(code, state.ownerId!!, serverOrigin(state))
            val details = app.api.call { enrollmentDetails(code.requestId) }
            check(
                details.deviceId == code.deviceId &&
                    details.ownerId == code.ownerId &&
                    details.expiresAt == code.expiresAt
            ) {
                "pairing_mismatch_or_expired"
            }
            val ciphertext = KeyCrypto.sealPairing(code, app.vault.bundle())
            val signature =
                app.vault.signature(details.signingMessage + ":" + KeyCrypto.hash(ciphertext))
            app.api.call {
                approveEnrollment(
                    code.requestId,
                    ApproveEnrollment(ciphertext, signature),
                )
            }
            Unit
        }

    suspend fun cancelEnrollment(): Unit =
        withContext(ioDispatcher) {
            if (app.vault.read().deviceToken != null) {
                try {
                    app.api.pending { cancelEnrollment() }
                } catch (error: ApiError) {
                    if (error.status != 401 && error.status != 410) throw error
                }
            }
            app.vault.update {
                it.copy(
                    active = false,
                    deviceToken = null,
                    deviceId = null,
                    enrollmentId = null,
                    enrollmentExpires = 0,
                    pairingSecret = null,
                    credentialOrigin = null,
                )
            }
            Unit
        }
}

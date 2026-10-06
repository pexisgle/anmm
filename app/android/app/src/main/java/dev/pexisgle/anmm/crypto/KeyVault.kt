package dev.pexisgle.anmm.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import dev.pexisgle.anmm.network.serverOrigin
import dev.pexisgle.anmm.network.serverUrl
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class PendingAccountReset(
    val requestId: String,
    val previousKeyId: String,
    val keys: KeyBundle,
)

@Serializable
data class VaultState(
    val protocolVersion: Int = 1,
    val databaseKey: String? = null,
    val masterKey: String? = null,
    val signingPrivate: String? = null,
    val signingPublic: String? = null,
    val keyOwner: String? = null,
    val keyOrigin: String? = null,
    val retainedKeys: List<KeyBundle> = emptyList(),
    val pendingAccountResets: List<PendingAccountReset> = emptyList(),
    val active: Boolean = false,
    val enrollmentId: String? = null,
    val enrollmentExpires: Long = 0,
    val pairingSecret: String? = null,
    val expectedKeyId: String? = null,
    val ownerId: String? = null,
    val deviceId: String? = null,
    val deviceToken: String? = null,
    val pendingVerifier: String? = null,
    val pendingAt: Long = 0,
    val serverOrigin: String? = null,
    val credentialOrigin: String? = null,
    val pendingOrigin: String? = null,
) {
    val pendingAccountReset: PendingAccountReset?
        get() = pendingAccountResets.firstOrNull {
            it.keys.ownerId == ownerId && it.keys.origin == serverOrigin(this)
        }
}

/** Select keys only after the server has authenticated the account, preserving other accounts. */
internal fun VaultState.forAccount(ownerId: String, origin: String): VaultState {
    val keys = retainedKeys.associateBy { it.origin to it.ownerId }.toMutableMap()
    if (masterKey != null) {
        val current =
            KeyCrypto.validate(
                KeyBundle(
                    ownerId = checkNotNull(keyOwner) { "key_required" },
                    origin = checkNotNull(keyOrigin) { "key_required" },
                    key = masterKey,
                    signingPrivate = checkNotNull(signingPrivate) { "key_required" },
                    signingPublic = checkNotNull(signingPublic) { "key_required" },
                )
            )
        keys[current.origin to current.ownerId] = current
    }
    val selected = keys.remove(origin to ownerId)
    return copy(
        masterKey = selected?.key,
        signingPrivate = selected?.signingPrivate,
        signingPublic = selected?.signingPublic,
        keyOwner = selected?.ownerId,
        keyOrigin = selected?.origin,
        retainedKeys = keys.values.toList(),
    )
}

class KeyVault(private val store: DataStore<VaultState>) {
    val states: Flow<VaultState> = store.data.map(::discardExpiredPairing)

    suspend fun read(): VaultState {
        try {
            val current = store.data.first()
            return if (discardExpiredPairing(current) != current) {
                store.updateData(::discardExpiredPairing)
            } else {
                current
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            throw IllegalStateException("vault_unavailable", error)
        }
    }

    suspend fun update(change: (VaultState) -> VaultState): VaultState = store.updateData {
        discardExpiredPairing(change(it))
    }

    private fun discardExpiredPairing(state: VaultState): VaultState =
        if (
            state.protocolVersion == 1 &&
                state.pairingSecret != null &&
                (state.active || state.enrollmentExpires <= System.currentTimeMillis())
        ) {
            state.copy(pairingSecret = null)
        } else {
            state
        }

    suspend fun generate(): VaultState = update { state ->
        check(state.masterKey == null && !state.active) { "key_already_exists" }
        val (privateKey, publicKey) = KeyCrypto.signingKeys()
        state.copy(
            protocolVersion = 1,
            masterKey = KeyCrypto.encode(KeyCrypto.bytes()),
            signingPrivate = privateKey,
            signingPublic = publicKey,
            keyOwner = state.ownerId,
            keyOrigin = serverOrigin(state),
        )
    }

    suspend fun bundle(): KeyBundle =
        read().let {
            KeyCrypto.validate(
                KeyBundle(
                    ownerId = it.keyOwner ?: error("key_required"),
                    origin = it.keyOrigin ?: error("key_required"),
                    key = it.masterKey ?: error("key_required"),
                    signingPrivate = it.signingPrivate ?: error("key_required"),
                    signingPublic = it.signingPublic ?: error("key_required"),
                )
            )
        }

    suspend fun importBundle(bundle: KeyBundle): VaultState {
        KeyCrypto.validate(bundle)
        return update { state ->
            check(!state.active) { "sign_out_before_import" }
            check(
                serverOrigin(state) == bundle.origin &&
                    (state.ownerId == null || state.ownerId == bundle.ownerId)
            ) {
                "key_mismatch"
            }
            check(
                state.expectedKeyId == null ||
                    state.expectedKeyId == KeyCrypto.hash(KeyCrypto.masterKey(bundle.key))
            ) {
                "key_mismatch"
            }
            state.copy(
                protocolVersion = 1,
                masterKey = bundle.key,
                signingPrivate = bundle.signingPrivate,
                signingPublic = bundle.signingPublic,
                keyOwner = bundle.ownerId,
                keyOrigin = bundle.origin,
            )
        }
    }

    suspend fun requireKey(): ByteArray =
        KeyCrypto.masterKey(read().masterKey ?: error("key_required"))

    suspend fun signature(message: String): String =
        KeyCrypto.sign(read().signingPrivate ?: error("key_required"), message)

    suspend fun ready(): Boolean =
        try {
            ready(read())
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            false
        }

    fun ready(state: VaultState): Boolean =
        runCatching {
                state.let {
                    it.protocolVersion == 1 &&
                        it.active &&
                        it.signingPrivate != null &&
                        it.signingPublic != null &&
                        it.keyOwner == it.ownerId &&
                        it.keyOrigin == serverOrigin(it) &&
                        it.deviceToken != null &&
                        it.deviceId != null &&
                        it.ownerId != null &&
                        it.masterKey != null &&
                        KeyCrypto.hash(KeyCrypto.masterKey(it.masterKey)) == it.expectedKeyId &&
                        it.credentialOrigin != null &&
                        serverUrl(it.credentialOrigin) == serverOrigin(it)
                }
            }
            .getOrDefault(false)
}

/** DataStore owns atomic writes and serialization of updates; this adapter only encrypts bytes. */
class VaultSerializer : Serializer<VaultState> {
    override val defaultValue = VaultState()
    private val alias = "anmm.e2ee.vault"

    override suspend fun readFrom(input: InputStream): VaultState {
        try {
            val bytes = input.readBytes()
            require(bytes.size >= 29 && bytes[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            cipher.updateAAD("anmm:e2ee:vault:v1".toByteArray())
            return KeyCrypto.json.decodeFromString<VaultState>(
                cipher.doFinal(bytes.copyOfRange(13, bytes.size)).toString(Charsets.UTF_8)
            )
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            throw CorruptionException("vault_unavailable", error)
        }
    }

    override suspend fun writeTo(t: VaultState, output: OutputStream) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD("anmm:e2ee:vault:v1".toByteArray())
        output.write(
            byteArrayOf(1) +
                cipher.iv +
                cipher.doFinal(KeyCrypto.json.encodeToString(t).toByteArray())
        )
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let {
            return it
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(
                            alias,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
            }
            .generateKey()
    }
}

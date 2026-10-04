package dev.pexisgle.anmm

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable data class VaultState(
    val protocolVersion: Int = 1,
    val databaseKey: String? = null,
    val masterKey: String? = null,
    val signingPrivate: String? = null,
    val signingPublic: String? = null,
    val keyOwner: String? = null,
    val keyOrigin: String? = null,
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
)
class KeyVault(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "credentials.enc"))
    private val alias = "anmm.e2ee.vault"
    @Synchronized fun read(): VaultState {
        if (!file.baseFile.exists()) return VaultState(protocolVersion=1)
        try {
            val bytes = file.readFully(); require(bytes.size >= 29 && bytes[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            cipher.updateAAD("anmm:e2ee:vault:v1".toByteArray())
            val state=KeyCrypto.json.decodeFromString<VaultState>(cipher.doFinal(bytes.copyOfRange(13, bytes.size)).toString(Charsets.UTF_8))
            val next=discardExpiredPairing(state)
            if(next!=state)write(next)
            return next
        } catch (error: Exception) { throw IllegalStateException("vault_unavailable") }
    }
    @Synchronized fun update(change: (VaultState) -> VaultState): VaultState {
        val next = discardExpiredPairing(change(read()))
        write(next)
        check(read() == next) { "key_storage_verification_failed" }
        return next
    }
    private fun discardExpiredPairing(state: VaultState): VaultState =
        if(state.protocolVersion==1 && state.pairingSecret!=null && (state.active || state.enrollmentExpires<=System.currentTimeMillis()))state.copy(pairingSecret=null) else state
    private fun write(next: VaultState) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key()); cipher.updateAAD("anmm:e2ee:vault:v1".toByteArray())
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(KeyCrypto.json.encodeToString(next).toByteArray())
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) } catch (error: Exception) { file.failWrite(output); throw error }
    }

    fun generate(): VaultState = update { state ->
        check(state.masterKey == null && !state.active) { "key_already_exists" }
        val (privateKey,publicKey)=KeyCrypto.signingKeys()
        state.copy(protocolVersion=1,masterKey=KeyCrypto.encode(KeyCrypto.bytes()),signingPrivate=privateKey,signingPublic=publicKey,keyOwner=state.ownerId,keyOrigin=serverOrigin(state))
    }
    fun bundle(): KeyBundle = read().let {KeyCrypto.validate(KeyBundle(ownerId=it.keyOwner ?: error("key_required"),origin=it.keyOrigin ?: error("key_required"),key=it.masterKey ?: error("key_required"),signingPrivate=it.signingPrivate ?: error("key_required"),signingPublic=it.signingPublic ?: error("key_required")))}
    fun importBundle(bundle: KeyBundle): VaultState {
        KeyCrypto.validate(bundle)
        return update {state ->
            check(!state.active) {"sign_out_before_import"}
            check(serverOrigin(state)==bundle.origin && (state.ownerId==null || state.ownerId==bundle.ownerId)) {"key_mismatch"}
            check(state.expectedKeyId==null || state.expectedKeyId==KeyCrypto.hash(KeyCrypto.masterKey(bundle.key))) {"key_mismatch"}
            state.copy(protocolVersion=1,masterKey=bundle.key,signingPrivate=bundle.signingPrivate,signingPublic=bundle.signingPublic,keyOwner=bundle.ownerId,keyOrigin=bundle.origin)
        }
    }
    fun requireKey(): ByteArray = KeyCrypto.masterKey(read().masterKey ?: error("key_required"))
    fun signature(message:String):String = KeyCrypto.sign(read().signingPrivate ?: error("key_required"),message)
    fun ready(state: VaultState? = null): Boolean = runCatching { (state ?: read()).let {
        it.protocolVersion==1 && it.active && it.signingPrivate!=null && it.signingPublic!=null &&
            it.keyOwner==it.ownerId && it.keyOrigin==serverOrigin(it) &&
            it.deviceToken != null && it.deviceId != null && it.ownerId != null && it.masterKey != null &&
            KeyCrypto.hash(KeyCrypto.masterKey(it.masterKey)) == it.expectedKeyId &&
            it.credentialOrigin != null && serverUrl(it.credentialOrigin) == serverOrigin(it)
    } }.getOrDefault(false)
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
}

package dev.pexisgle.anmm

import dev.pexisgle.anmm.crypto.KeyBundle
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.PairingCode
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.data.with
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class KeyCryptoTest {
    private val origin = "https://fixture.example:8443"
    private val owner = "fixture-owner"
    private val id = "11111111-1111-4111-8111-111111111111"
    private val mutation = "22222222-2222-4222-8222-222222222222"

    private fun bundle(): KeyBundle {
        val (privateKey, publicKey) = KeyCrypto.signingKeys()
        return KeyBundle(
            ownerId = owner,
            origin = origin,
            key = KeyCrypto.encode(KeyCrypto.bytes()),
            signingPrivate = privateKey,
            signingPublic = publicKey,
        )
    }

    private fun code() =
        PairingCode(
            ownerId = owner,
            origin = origin,
            deviceId = id,
            requestId = KeyCrypto.encode(KeyCrypto.bytes()),
            secret = KeyCrypto.encode(KeyCrypto.bytes()),
            expiresAt = System.currentTimeMillis() + 240000,
        )

    private fun changed(value: String): String =
        KeyCrypto.encode(KeyCrypto.decode(value).also { it[0] = (it[0].toInt() xor 1).toByte() })

    private fun rejected(message: String, action: () -> Unit) {
        val error = assertThrows(IllegalArgumentException::class.java) { action() }
        assertEquals(message, error.message)
    }

    @Test
    fun recoveryPreservesEntireBundleAndRejectsWrongPasswordAndInvalidFormat() {
        val bundle = bundle()
        val password = "日本語の復旧用-password".toCharArray()
        val first = KeyCrypto.exportBundle(bundle, password)
        val second = KeyCrypto.exportBundle(bundle, password)
        assertNotEquals(first, second)
        for (secret in
            listOf(
                bundle.key,
                bundle.signingPrivate,
                bundle.signingPublic,
                bundle.ownerId,
                bundle.origin,
            )) {
            assertFalse(first.contains(secret))
        }
        assertEquals(bundle, KeyCrypto.importBundle(first, password))
        rejected("recovery_password_or_file_invalid") {
            KeyCrypto.importBundle(first, "incorrect-password".toCharArray())
        }
        val recovery = KeyCrypto.json.parseToJsonElement(first).jsonObject
        for ((field, value) in
            listOf(
                "v" to JsonPrimitive(2),
                "alg" to JsonPrimitive("A256GCM"),
                "iterations" to JsonPrimitive(1),
                "salt" to JsonPrimitive(KeyCrypto.encode(ByteArray(15))),
                "nonce" to JsonPrimitive(changed(recovery.string("nonce"))),
                "ciphertext" to JsonPrimitive(changed(recovery.string("ciphertext"))),
            )) {
            rejected("recovery_password_or_file_invalid") {
                KeyCrypto.importBundle(recovery.with(field to value).toString(), password)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.importBundle(" ".repeat(16385), password)
        }
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.exportBundle(bundle, "short".toCharArray())
        }
    }

    @Test
    fun bundleRequiresCurrentVersionCanonicalOriginAndMatchingSigningPair() {
        val bundle = bundle()
        assertEquals(bundle, KeyCrypto.validate(bundle))
        for (invalid in
            listOf(
                bundle.copy(v = 2),
                bundle.copy(ownerId = ""),
                bundle.copy(origin = "$origin/"),
                bundle.copy(origin = "http://fixture.example"),
                bundle.copy(key = KeyCrypto.encode(ByteArray(16))),
                bundle.copy(signingPublic = KeyCrypto.signingKeys().second),
            )) {
            assertThrows(IllegalArgumentException::class.java) { KeyCrypto.validate(invalid) }
        }
    }

    @Test
    fun contentRoundTripUsesFreshNoncesAndAuthenticatesEveryAadField() {
        val key = KeyCrypto.bytes()
        val keyId = KeyCrypto.hash(key)
        val data = buildJsonObject {
            put("body", "秘密の通知 日本語")
            put("empty", "")
            put("coordinate", 35.123456)
            put("deleted_at", JsonNull)
        }
        fun seal() = KeyCrypto.seal(key, keyId, owner, "memo", id, 7, mutation, data)
        val envelope = seal()
        val second = seal()
        assertNotEquals(envelope.string("nonce"), second.string("nonce"))
        assertFalse(envelope.toString().contains(data.string("body")))
        assertEquals(12, KeyCrypto.decode(envelope.string("nonce")).size)
        assertEquals(data, KeyCrypto.open(key, keyId, owner, "memo", id, 7, mutation, envelope))
        val attempts =
            listOf<() -> Unit>(
                { KeyCrypto.open(key, keyId, "other-owner", "memo", id, 7, mutation, envelope) },
                { KeyCrypto.open(key, keyId, owner, "task", id, 7, mutation, envelope) },
                { KeyCrypto.open(key, keyId, owner, "memo", mutation, 7, mutation, envelope) },
                { KeyCrypto.open(key, keyId, owner, "memo", id, 8, mutation, envelope) },
                { KeyCrypto.open(key, keyId, owner, "memo", id, 7, id, envelope) },
                {
                    KeyCrypto.open(
                        key,
                        KeyCrypto.hash(KeyCrypto.bytes()),
                        owner,
                        "memo",
                        id,
                        7,
                        mutation,
                        envelope,
                    )
                },
                {
                    KeyCrypto.open(
                        KeyCrypto.bytes(),
                        keyId,
                        owner,
                        "memo",
                        id,
                        7,
                        mutation,
                        envelope,
                    )
                },
                { KeyCrypto.open(key, keyId, owner, "memo", id, 0, mutation, envelope) },
            )
        attempts.forEach { rejected("decryption_failed", it) }
        for ((field, value) in
            listOf(
                "v" to JsonPrimitive(2),
                "alg" to JsonPrimitive("A128GCM"),
                "key_id" to JsonPrimitive(KeyCrypto.hash(KeyCrypto.bytes())),
                "nonce" to JsonPrimitive(changed(envelope.string("nonce"))),
                "ciphertext" to JsonPrimitive(changed(envelope.string("ciphertext"))),
            )) {
            rejected("decryption_failed") {
                KeyCrypto.open(
                    key,
                    keyId,
                    owner,
                    "memo",
                    id,
                    7,
                    mutation,
                    envelope.with(field to value),
                )
            }
        }
        for (field in envelope.keys) {
            rejected("decryption_failed") {
                KeyCrypto.open(
                    key,
                    keyId,
                    owner,
                    "memo",
                    id,
                    7,
                    mutation,
                    JsonObject(envelope - field),
                )
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.seal(key, "wrong-key-id", owner, "memo", id, 7, mutation, data)
        }
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.seal(key, keyId, owner, "memo", id, 0, mutation, data)
        }
    }

    @Test
    fun pairingBindsQrMetadataAndSecretAndRejectsAccountMismatch() {
        val code = code()
        val bundle = bundle()
        val encrypted = KeyCrypto.sealPairing(code, bundle)
        assertEquals(bundle, KeyCrypto.openPairing(code, encrypted))
        assertNotEquals(encrypted, KeyCrypto.sealPairing(code, bundle))
        for (secret in listOf(bundle.key, bundle.signingPrivate, code.secret)) {
            assertFalse(encrypted.contains(secret))
        }
        for (altered in
            listOf(
                code.copy(ownerId = "other-owner"),
                code.copy(origin = "https://other.example"),
                code.copy(deviceId = mutation),
                code.copy(requestId = KeyCrypto.encode(KeyCrypto.bytes())),
                code.copy(expiresAt = code.expiresAt + 1),
                code.copy(secret = KeyCrypto.encode(KeyCrypto.bytes())),
            )) {
            rejected("pairing_decryption_failed") { KeyCrypto.openPairing(altered, encrypted) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.sealPairing(code.copy(ownerId = "other-owner"), bundle)
        }
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.sealPairing(code.copy(origin = "https://other.example"), bundle)
        }
        val envelope = KeyCrypto.json.parseToJsonElement(encrypted).jsonObject
        for ((field, value) in
            listOf(
                "v" to JsonPrimitive(2),
                "nonce" to JsonPrimitive(changed(envelope.string("nonce"))),
                "ciphertext" to JsonPrimitive(changed(envelope.string("ciphertext"))),
            )) {
            rejected("pairing_decryption_failed") {
                KeyCrypto.openPairing(code, envelope.with(field to value).toString())
            }
        }
    }

    @Test
    fun pairingRequiresCurrentVersionMatchingOriginOwnerValidIdentifiersAndUnexpiredSecret() {
        val now = 1700000000000L
        val valid = code().copy(expiresAt = now + 300000)
        assertEquals(valid, KeyCrypto.validatePairing(valid, owner, origin, now))
        for (invalid in
            listOf(
                valid.copy(v = 2),
                valid.copy(ownerId = "other-owner"),
                valid.copy(origin = "https://other.example"),
                valid.copy(deviceId = "not-a-uuid"),
                valid.copy(requestId = "a".repeat(42)),
                valid.copy(secret = KeyCrypto.encode(ByteArray(31))),
                valid.copy(expiresAt = now),
                valid.copy(expiresAt = now + 300001),
            )) {
            assertThrows(IllegalArgumentException::class.java) {
                KeyCrypto.validatePairing(invalid, owner, origin, now)
            }
        }
    }

    @Test
    fun pairingRejectsMalformedUuidEvenWhenLengthAndCharactersMatch() {
        val valid = code()
        for (invalid in listOf("-".repeat(36), "a".repeat(36))) {
            assertThrows(IllegalArgumentException::class.java) {
                KeyCrypto.validatePairing(valid.copy(deviceId = invalid), owner, origin)
            }
        }
    }

    @Test
    fun p256SignaturesAre64ByteP1363AndInteroperateWithIndependentJca() {
        val (privateKey, publicKey) = KeyCrypto.signingKeys()
        val message = "anmm:e2ee:activate:v1:日本語:$owner:$id"
        assertEquals(91, KeyCrypto.decode(publicKey).size)
        val jca = KeyFactory.getInstance("EC")
        val public = jca.generatePublic(X509EncodedKeySpec(KeyCrypto.decode(publicKey)))
        // Repetition exercises DER INTEGER leading zeros and high-bit padding.
        repeat(64) {
            val signature = KeyCrypto.sign(privateKey, message)
            assertEquals(64, KeyCrypto.decode(signature).size)
            assertTrue(KeyCrypto.verify(publicKey, message, signature))
            assertTrue(
                Signature.getInstance("SHA256withECDSAinP1363Format").run {
                    initVerify(public)
                    update(message.toByteArray(Charsets.UTF_8))
                    verify(KeyCrypto.decode(signature))
                }
            )
            assertFalse(KeyCrypto.verify(publicKey, "$message:changed", signature))
            assertFalse(KeyCrypto.verify(publicKey, message, changed(signature)))
        }
        val independent =
            Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initSign(jca.generatePrivate(PKCS8EncodedKeySpec(KeyCrypto.decode(privateKey))))
                update(message.toByteArray(Charsets.UTF_8))
                KeyCrypto.encode(sign())
            }
        assertTrue(KeyCrypto.verify(publicKey, message, independent))
        for (invalid in
            listOf(
                "!",
                KeyCrypto.encode(ByteArray(63)),
                KeyCrypto.encode(ByteArray(65)),
            )) {
            assertFalse(KeyCrypto.verify(publicKey, message, invalid))
        }
        assertFalse(KeyCrypto.verify(KeyCrypto.signingKeys().second, message, independent))
    }

    @Test
    fun keyLengthCanonicalBase64AndHmacAgreement() {
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.masterKey(KeyCrypto.encode(ByteArray(16)))
        }
        for (invalid in listOf("", "AA=", "AB", "+/8", "AA\n")) {
            assertThrows(IllegalArgumentException::class.java) {
                KeyCrypto.decode(invalid)
            }
        }
        assertEquals(
            "DumT0LAJOgdAUnXAdrEhIO6BpGTObEX0AuhL1fw2PnQ",
            KeyCrypto.proof(ByteArray(32), "key-check:test"),
        )
        assertEquals(KeyCrypto.hash("日本語".toByteArray(Charsets.UTF_8)), KeyCrypto.hash("日本語"))
    }
}

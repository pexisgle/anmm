package dev.pexisgle.anmm

import dev.pexisgle.anmm.crypto.KeyCrypto
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Fixed vectors produced independently by Node WebCrypto, the server's crypto API. */
class KeyCryptoInteropTest {
    private val key = KeyCrypto.decode("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
    private val keyId = "Yw3NKWbEM2aRElRIu7JbT_QSpJxzLbLIq8G4WBvXEN0"
    private val id = "11111111-1111-4111-8111-111111111111"
    private val mutation = "22222222-2222-4222-8222-222222222222"

    @Test
    fun webCryptoHkdfAndAuthenticatedContentVector() {
        assertEquals(keyId, KeyCrypto.hash(key))
        assertEquals(
            "m93dJEsUMZUTa43TinT2doSxUvPR8_bIiS2LMP2HsKA",
            KeyCrypto.encode(
                KeyCrypto.hkdf(key, "anmm:e2ee:v1".toByteArray(), "content:memo".toByteArray())
            ),
        )
        val envelope = buildJsonObject {
            put("v", 1)
            put("alg", "A256GCM")
            put("key_id", keyId)
            put("nonce", "ICEiIyQlJicoKSor")
            put(
                "ciphertext",
                "EMcG7nzcZlBcjfzc-1SLGCeBdp-JjFMLFQkQGXS1OG3Ceg-pRW0PATu81por1Jx8aNUKto-FmJ7IhWde9vcY8gcglXkS9UfJSO3cZ1d9BbqwX0s1C0EeZO-VF9QLCP7EW7gch52uPQOiBf-kzdqGfjiI",
            )
        }
        val expected = buildJsonObject {
            put("body", "秘密のメモ")
            put("created_at", 1700000000000L)
            put("updated_at", 1700000000000L)
            put("deleted_at", JsonNull)
        }
        assertEquals(
            expected,
            KeyCrypto.open(key, keyId, "vector-owner", "memo", id, 7, mutation, envelope),
        )
    }

    @Test
    fun webCryptoP256P1363SignatureVector() {
        val publicKey =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEi-IJ8-yTxbB3Olio5zceS9emynh8Je401inp-V3t1RvXzz52X-kvwHtu3xku9VKcys_IU4LhnV_z8XCpTcyazw"
        val message = "anmm:e2ee:activate:v1:vector-owner:$id:$keyId"
        val signature =
            "QXhZyMKhIgC92XVhTQZC43JCaXv-CJdYyWo1i9TcUNp-4VS18oynM6jZaEMCuzv79HAceRkafmaoaMnnggKDkA"
        assertEquals(64, KeyCrypto.decode(signature).size)
        assertTrue(KeyCrypto.verify(publicKey, message, signature))
        assertFalse(
            KeyCrypto.verify(publicKey, message.replace("vector-owner", "other-owner"), signature)
        )
    }
}

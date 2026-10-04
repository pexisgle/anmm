package dev.pexisgle.anmm

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class QueueCryptoTest {
    @Test fun independentNodeWebCryptoVectorDecryptsOnAndroidCryptoWithSha256MgfAndOaepLabel() {
        val text=javaClass.getResourceAsStream("/queue-webcrypto.json")!!.bufferedReader().use {it.readText()}
        val vector=KeyCrypto.json.parseToJsonElement(text).jsonObject
        QueueCrypto.validatePair(vector.string("private_key"),vector.string("public_key"))
        assertEquals(vector["data"],QueueCrypto.open(vector.string("private_key"),vector.string("origin"),vector.string("owner"),vector["claim"]!!.jsonObject))
    }
    private fun claim(keyId: String)=buildJsonObject {
        put("operation_id",UUID.randomUUID().toString());put("created_at",1728060000000L);put("expires_at",1728060000000L+7L*86400000);put("epoch",2)
        put("scopes",buildJsonArray {add("anmm:read");add("anmm:write")});put("key_id",keyId)
    }
    @Test fun encryptedQueueSurvivesKeyTransferButRejectsEveryChangedContextAndBody() {
        val (privateKey,publicKey)=QueueCrypto.keys();QueueCrypto.validatePair(privateKey,publicKey)
        val c=claim(KeyCrypto.hash(KeyCrypto.decode(publicKey)))
        val data=buildJsonObject {put("tool","memos.add");put("args",buildJsonObject {put("body","秘密の操作")})}
        val envelope=QueueCrypto.seal(publicKey,"https://example.com","owner",c,data)
        assertFalse(envelope.toString().contains("秘密"))
        val complete=c.with("envelope" to envelope)
        assertEquals(data,QueueCrypto.open(privateKey,"https://example.com","owner",complete))
        assertThrows(IllegalArgumentException::class.java) {QueueCrypto.open(privateKey,"https://other.example","owner",complete)}
        assertThrows(IllegalArgumentException::class.java) {QueueCrypto.open(privateKey,"https://example.com","other-owner",complete)}
        for((field,value) in listOf("operation_id" to JsonPrimitive(UUID.randomUUID().toString()),"created_at" to JsonPrimitive(1),"expires_at" to JsonPrimitive(2),"epoch" to JsonPrimitive(3),"key_id" to JsonPrimitive("different"),"scopes" to buildJsonArray {add("anmm:write")})) {
            assertThrows(IllegalArgumentException::class.java) {QueueCrypto.open(privateKey,"https://example.com","owner",complete.with(field to value))}
        }
        val changed=KeyCrypto.decode(envelope.string("ciphertext"));changed[0]=(changed[0].toInt() xor 1).toByte()
        assertThrows(IllegalArgumentException::class.java) {QueueCrypto.open(privateKey,"https://example.com","owner",complete.with("envelope" to envelope.with("ciphertext" to JsonPrimitive(KeyCrypto.encode(changed)))))}
    }
    @Test fun accountWrappedPrivateKeyUsesExistingRecoveryBundleWithoutAddingServerSecrets() {
        val account=KeyCrypto.bytes();val accountId=KeyCrypto.hash(account);val (privateKey,publicKey)=QueueCrypto.keys();val id=KeyCrypto.hash(KeyCrypto.decode(publicKey))
        val body=buildJsonObject {put("private_key",privateKey);put("public_key",publicKey)}
        val encrypted=KeyCrypto.seal(account,accountId,"owner","queue-key",id,1,id,body)
        val restored=KeyCrypto.open(account.copyOf(),accountId,"owner","queue-key",id,1,id,encrypted)
        QueueCrypto.validatePair(restored.string("private_key"),restored.string("public_key"))
        val c=claim(id);val data=buildJsonObject {put("tool","tasks.create");put("args",buildJsonObject {put("title","Recovered")})}
        val sealed=c.with("envelope" to QueueCrypto.seal(publicKey,"https://example.com","owner",c,data))
        assertEquals(data,QueueCrypto.open(restored.string("private_key"),"https://example.com","owner",sealed))
        assertThrows(IllegalArgumentException::class.java) {KeyCrypto.open(KeyCrypto.bytes(),accountId,"owner","queue-key",id,1,id,encrypted)}
    }
}

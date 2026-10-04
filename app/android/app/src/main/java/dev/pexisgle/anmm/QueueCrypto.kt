package dev.pexisgle.anmm

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec
import java.security.spec.MGF1ParameterSpec
import kotlinx.serialization.json.*

internal object QueueCrypto {
    fun keys(): Pair<String,String> = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair().let {
        KeyCrypto.encode(it.private.encoded) to KeyCrypto.encode(it.public.encoded)
    }
    fun validatePair(privateKey: String, publicKey: String) {
        val factory=KeyFactory.getInstance("RSA")
        val privateValue=factory.generatePrivate(PKCS8EncodedKeySpec(KeyCrypto.decode(privateKey))) as RSAPrivateCrtKey
        val publicValue=factory.generatePublic(X509EncodedKeySpec(KeyCrypto.decode(publicKey))) as RSAPublicKey
        require(publicValue.modulus.bitLength()==3072 && publicValue.publicExponent.toInt()==65537 && privateValue.modulus==publicValue.modulus && privateValue.publicExponent==publicValue.publicExponent) { "queue_key_mismatch" }
        val probe=KeyCrypto.bytes(32);val aad="anmm:queue-key-check:v1".toByteArray()
        val encrypted=rsa(Cipher.ENCRYPT_MODE,publicKey,probe,aad)
        require(rsa(Cipher.DECRYPT_MODE,privateKey,encrypted,aad).contentEquals(probe)) { "queue_key_mismatch" }
    }
    private fun rsa(mode: Int,key: String,value: ByteArray,aad: ByteArray): ByteArray {
        val factory=KeyFactory.getInstance("RSA")
        val parsed=if(mode==Cipher.ENCRYPT_MODE)factory.generatePublic(X509EncodedKeySpec(KeyCrypto.decode(key))) else factory.generatePrivate(PKCS8EncodedKeySpec(KeyCrypto.decode(key)))
        return Cipher.getInstance("RSA/ECB/OAEPPadding").run {
            init(mode,parsed,OAEPParameterSpec("SHA-256","MGF1",MGF1ParameterSpec.SHA256,PSource.PSpecified(aad)));doFinal(value)
        }
    }
    fun keyMessage(origin: String,owner: String,accountKeyId: String,config: JsonObject): String = buildJsonArray {
        add("anmm");add("queue-key");add(1);add(origin);add(owner);add(accountKeyId);add(config.string("key_id"));add(config.string("public_key"));add(config["wrapped_private"]!!.toString())
    }.toString()
    fun settingMessage(origin: String,owner: String,keyId: String,revision: Long,enabled: Boolean): String = buildJsonArray {
        add("anmm");add("queue-setting");add(1);add(origin);add(owner);add(keyId);add(revision);add(enabled)
    }.toString()
    fun aad(origin: String,owner: String,claim: JsonObject): ByteArray = buildJsonArray {
        add("anmm");add("mcp-queue");add(1);add(origin);add(owner);add(claim.string("operation_id"));add(claim.long("created_at"));add(claim.long("expires_at"));add(claim.long("epoch"));add(claim["scopes"]!!);add(claim.string("key_id"))
    }.toString().toByteArray(Charsets.UTF_8)
    fun open(privateKey: String,origin: String,owner: String,claim: JsonObject): JsonObject {
        try {
            val envelope=claim["envelope"]!!.jsonObject;require(envelope.long("v")==1L && envelope.string("alg")=="RSA-OAEP-256+A256GCM")
            val aad=aad(origin,owner,claim);val key=rsa(Cipher.DECRYPT_MODE,privateKey,KeyCrypto.decode(envelope.string("wrapped_key")),aad)
            val nonce=KeyCrypto.decode(envelope.string("nonce"));require(key.size==32 && nonce.size==12)
            val clear=Cipher.getInstance("AES/GCM/NoPadding").run {init(Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,nonce));updateAAD(aad);doFinal(KeyCrypto.decode(envelope.string("ciphertext")))}
            return KeyCrypto.json.parseToJsonElement(clear.toString(Charsets.UTF_8)).jsonObject
        }catch(error: Exception){throw IllegalArgumentException("queue_decryption_failed",error)}
    }
    // Also used by interoperability tests; production queue encryption runs in Workers.
    fun seal(publicKey: String,origin: String,owner: String,claim: JsonObject,data: JsonObject): JsonObject {
        val key=KeyCrypto.bytes(32);val nonce=KeyCrypto.bytes(12);val aad=aad(origin,owner,claim)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding").run {init(Cipher.ENCRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,nonce));updateAAD(aad);doFinal(data.toString().toByteArray(Charsets.UTF_8))}
        return buildJsonObject {put("v",1);put("alg","RSA-OAEP-256+A256GCM");put("nonce",KeyCrypto.encode(nonce));put("wrapped_key",KeyCrypto.encode(rsa(Cipher.ENCRYPT_MODE,publicKey,key,aad)));put("ciphertext",KeyCrypto.encode(cipher))}
    }
}

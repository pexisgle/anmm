package dev.pexisgle.anmm

import java.security.*
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable data class KeyBundle(val v: Int = 1, val ownerId: String, val origin: String, val key: String, val signingPrivate: String, val signingPublic: String)
@Serializable data class PairingCode(val v: Int = 1, val ownerId: String, val origin: String, val deviceId: String, val requestId: String, val secret: String, val expiresAt: Long)

object KeyCrypto {
    private val random = SecureRandom()
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    fun bytes(count: Int = 32) = ByteArray(count).also(random::nextBytes)
    fun encode(value: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(value)
    fun decode(value: String): ByteArray {
        require(value.matches(Regex("[A-Za-z0-9_-]+"))) { "invalid_encoding" }
        return Base64.getUrlDecoder().decode(value).also { require(encode(it) == value) { "invalid_encoding" } }
    }
    fun masterKey(value: String): ByteArray = decode(value).also { require(it.size == 32) { "invalid_key" } }
    fun hash(value: ByteArray): String = encode(MessageDigest.getInstance("SHA-256").digest(value))
    fun hash(value: String): String = hash(value.toByteArray(Charsets.UTF_8))
    private fun mac(key: ByteArray, value: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key,"HmacSHA256")); doFinal(value) }
    fun proof(key: ByteArray, value: String): String = encode(mac(key,value.toByteArray(Charsets.UTF_8)))
    fun hkdf(key: ByteArray, salt: ByteArray, info: ByteArray): ByteArray = mac(mac(salt,key),info + byteArrayOf(1))
    fun signingKeys(): Pair<String,String> {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"),random) }.generateKeyPair()
        return encode(pair.private.encoded) to encode(pair.public.encoded)
    }
    fun sign(privateKey: String, message: String): String {
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(decode(privateKey)))
        val der = Signature.getInstance("SHA256withECDSA").run { initSign(key,random); update(message.toByteArray(Charsets.UTF_8)); sign() }
        // Java/Android uses DER; WebCrypto uses 64-byte IEEE P1363 signatures.
        require(der[0] == 0x30.toByte() && der[2] == 2.toByte())
        val rSize=der[3].toInt() and 255; val sOffset=4+rSize
        require(der[sOffset] == 2.toByte()); val sSize=der[sOffset+1].toInt() and 255
        fun integer(start:Int,size:Int):ByteArray { val value=der.copyOfRange(start,start+size).dropWhile {it==0.toByte()}.toByteArray(); require(value.size<=32); return ByteArray(32-value.size)+value }
        return encode(integer(4,rSize)+integer(sOffset+2,sSize))
    }
    fun verify(publicKey: String, message: String, signature: String): Boolean = runCatching {
        val raw=decode(signature);require(raw.size==64)
        fun integer(value:ByteArray):ByteArray { val stripped=value.dropWhile {it==0.toByte()}.toByteArray().let {if(it.isEmpty())byteArrayOf(0)else it};val positive=if((stripped[0].toInt() and 128)!=0)byteArrayOf(0)+stripped else stripped;return byteArrayOf(2,positive.size.toByte())+positive }
        val content=integer(raw.copyOfRange(0,32))+integer(raw.copyOfRange(32,64));val der=byteArrayOf(0x30,content.size.toByte())+content
        val key=KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decode(publicKey)))
        Signature.getInstance("SHA256withECDSA").run {initVerify(key);update(message.toByteArray(Charsets.UTF_8));verify(der)}
    }.getOrDefault(false)
    fun validate(bundle: KeyBundle): KeyBundle {
        require(bundle.v==1 && bundle.ownerId.isNotBlank() && serverUrl(bundle.origin)==bundle.origin) { "invalid_key_bundle" }
        masterKey(bundle.key)
        require(verify(bundle.signingPublic,"anmm:e2ee:bundle:v1",sign(bundle.signingPrivate,"anmm:e2ee:bundle:v1"))) { "invalid_key_bundle" }
        return bundle
    }
    private fun aad(owner: String,kind: String,id: String,version: Long,mutationId: String,keyId: String): ByteArray = buildJsonArray {
        add("anmm");add(1);add(owner);add(kind);add(id);add(version);add(mutationId);add(keyId)
    }.toString().toByteArray(Charsets.UTF_8)
    private fun crypt(mode: Int,key:ByteArray,nonce:ByteArray,aad:ByteArray,data:ByteArray):ByteArray {
        require(key.size==32 && nonce.size==12)
        return Cipher.getInstance("AES/GCM/NoPadding").run {init(mode,SecretKeySpec(key,"AES"),GCMParameterSpec(128,nonce));updateAAD(aad);doFinal(data)}
    }
    fun seal(key:ByteArray,keyId:String,owner:String,kind:String,id:String,version:Long,mutationId:String,data:JsonObject):JsonObject {
        require(hash(key)==keyId && version>0)
        val nonce=bytes(12);val derived=hkdf(key,"anmm:e2ee:v1".toByteArray(),"content:$kind".toByteArray())
        return buildJsonObject {put("v",1);put("alg","A256GCM");put("key_id",keyId);put("nonce",encode(nonce));put("ciphertext",encode(crypt(Cipher.ENCRYPT_MODE,derived,nonce,aad(owner,kind,id,version,mutationId,keyId),data.toString().toByteArray(Charsets.UTF_8))))}
    }
    fun open(key:ByteArray,keyId:String,owner:String,kind:String,id:String,version:Long,mutationId:String,envelope:JsonObject):JsonObject {
        try {
            require(envelope.long("v")==1L && envelope.string("alg")=="A256GCM" && envelope.string("key_id")==keyId && hash(key)==keyId && version>0)
            val derived=hkdf(key,"anmm:e2ee:v1".toByteArray(),"content:$kind".toByteArray())
            val plaintext=crypt(Cipher.DECRYPT_MODE,derived,decode(envelope.string("nonce")),aad(owner,kind,id,version,mutationId,keyId),decode(envelope.string("ciphertext")))
            return json.parseToJsonElement(plaintext.toString(Charsets.UTF_8)).jsonObject
        } catch(error:Exception) {throw IllegalArgumentException("decryption_failed")}
    }
    private fun pairingAad(code:PairingCode):ByteArray = buildJsonArray {add("anmm");add(1);add("pairing");add(code.origin);add(code.ownerId);add(code.deviceId);add(code.requestId);add(code.expiresAt)}.toString().toByteArray(Charsets.UTF_8)
    fun validatePairing(code:PairingCode,owner:String,origin:String,now:Long=System.currentTimeMillis()):PairingCode {
        require(code.v==1 && code.ownerId==owner && code.origin==origin && code.expiresAt>now && code.expiresAt-now<=300000) { "pairing_mismatch_or_expired" }
        require(code.deviceId.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) && code.requestId.matches(Regex("[A-Za-z0-9_-]{43}"))) { "invalid_pairing_code" }
        masterKey(code.secret);return code
    }
    fun sealPairing(code:PairingCode,bundle:KeyBundle):String {
        validatePairing(code,bundle.ownerId,bundle.origin);validate(bundle)
        val nonce=bytes(12);val key=hkdf(masterKey(code.secret),"anmm:e2ee:pairing:v1".toByteArray(),pairingAad(code))
        return buildJsonObject {put("v",1);put("nonce",encode(nonce));put("ciphertext",encode(crypt(Cipher.ENCRYPT_MODE,key,nonce,pairingAad(code),json.encodeToString(bundle).toByteArray(Charsets.UTF_8))))}.toString()
    }
    fun openPairing(code:PairingCode,value:String):KeyBundle {
        validatePairing(code,code.ownerId,code.origin)
        try {
            require(value.toByteArray().size<=16384)
            val envelope=json.parseToJsonElement(value).jsonObject;require(envelope.long("v")==1L)
            val key=hkdf(masterKey(code.secret),"anmm:e2ee:pairing:v1".toByteArray(),pairingAad(code))
            val data=crypt(Cipher.DECRYPT_MODE,key,decode(envelope.string("nonce")),pairingAad(code),decode(envelope.string("ciphertext")))
            return validate(json.decodeFromString<KeyBundle>(data.toString(Charsets.UTF_8))).also {require(it.ownerId==code.ownerId&&it.origin==code.origin)}
        } catch(error:Exception) {throw IllegalArgumentException("pairing_decryption_failed")}
    }
    private const val ITERATIONS=600000
    @Serializable private data class Recovery(val v: Int = 1,val alg:String="PBKDF2-SHA256+A256GCM",val iterations:Int=ITERATIONS,val salt:String,val nonce:String,val ciphertext:String)
    fun exportBundle(bundle:KeyBundle,password:CharArray):String {
        validate(bundle);require(password.size>=12) {"password_requires_12_characters"}
        val salt=bytes(16);val nonce=bytes(12)
        val data=crypt(Cipher.ENCRYPT_MODE,passwordKey(password,salt),nonce,"anmm:e2ee:recovery:v1".toByteArray(),json.encodeToString(bundle).toByteArray(Charsets.UTF_8))
        return json.encodeToString(Recovery(salt=encode(salt),nonce=encode(nonce),ciphertext=encode(data)))
    }
    fun importBundle(file:String,password:CharArray):KeyBundle {
        require(file.toByteArray().size<=16384) {"recovery_too_large"}
        try {
            val recovery=json.decodeFromString<Recovery>(file);require(recovery.v==1 && recovery.alg=="PBKDF2-SHA256+A256GCM" && recovery.iterations==ITERATIONS)
            val salt=decode(recovery.salt);require(salt.size==16)
            val data=crypt(Cipher.DECRYPT_MODE,passwordKey(password,salt),decode(recovery.nonce),"anmm:e2ee:recovery:v1".toByteArray(),decode(recovery.ciphertext))
            return validate(json.decodeFromString<KeyBundle>(data.toString(Charsets.UTF_8)))
        }catch(error:Exception) {throw IllegalArgumentException("recovery_password_or_file_invalid")}
    }
    private fun passwordKey(password:CharArray,salt:ByteArray):ByteArray {
        val spec=PBEKeySpec(password,salt,ITERATIONS,256)
        return try {SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded}finally {spec.clearPassword()}
    }
}

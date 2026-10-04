package dev.pexisgle.anmm

import android.net.Uri
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Google proves account identity; a separate signing proof activates data access. */
class AuthController(private val app: AnmmApplication) {
    fun startUrl(): Uri {
        check(!app.vault.ready()) { "sign_out_before_login" }
        val verifier=KeyCrypto.encode(KeyCrypto.bytes())
        val state=app.vault.update {it.copy(pendingVerifier=verifier,pendingAt=System.currentTimeMillis(),pendingOrigin=serverOrigin(it))}
        return Uri.parse(state.pendingOrigin+"/auth/google/start").buildUpon().appendQueryParameter("challenge",KeyCrypto.hash(verifier)).build()
    }
    fun action(uri: Uri): Pair<String,String>? {
        val trusted=(sameServer(uri.toString(),app.api.origin)&&uri.path in listOf("/app/login","/app/connect"))||(uri.scheme=="anmm"&&uri.host in listOf("login","connect"))
        if(!trusted)return null
        val action=if(uri.path=="/app/login"||uri.host=="login")"login" else "connect"
        val token=uri.getQueryParameter(if(action=="login")"ticket"else"request")?:return null
        if(!Regex("[A-Za-z0-9_-]{43}").matches(token))return null
        return action to token
    }
    suspend fun login(ticket:String) {
        app.sync.exclusive {
            val state=app.vault.read()
            check(state.pendingVerifier!=null&&state.pendingOrigin==serverOrigin(state)&&System.currentTimeMillis()-state.pendingAt in 0..300000) {"login_expired"}
            val result=app.api.request("/api/v1/enroll",buildJsonObject {put("ticket",ticket);put("verifier",state.pendingVerifier)},authenticated=false)
            check(result.string("owner_id").isNotBlank()&&result.string("device_token").isNotBlank()) {"invalid_server_response"}
            app.vault.update {it.copy(protocolVersion=1,ownerId=result.string("owner_id"),deviceId=result.string("device_id"),deviceToken=result.string("device_token"),credentialOrigin=serverOrigin(state),active=false,enrollmentId=result.string("request_id"),enrollmentExpires=result.long("expires_at"),expectedKeyId=result.string("key_id").takeIf {value->value.isNotBlank()},pendingVerifier=null,pendingOrigin=null,pendingAt=0,pairingSecret=null)}
        }
        resumeEnrollment()
    }
    suspend fun snapshot():JsonObject = app.api.request("/api/v1/enrollment",pending=true)
    suspend fun initialize() {
        app.sync.exclusive {
            val details=snapshot();check(details.bool("setup_required")) {"account_already_initialized"}
            if(app.vault.read().masterKey==null)app.vault.generate()
            finish(details,true)
        }
        activated()
    }
    suspend fun resumeEnrollment():Boolean {
        val complete=app.sync.exclusive {
            val state=app.vault.read()
            if(state.deviceToken==null||state.active)return@exclusive state.active
            if(state.enrollmentExpires<=System.currentTimeMillis()) {app.vault.update {it.copy(pairingSecret=null)};throw IllegalStateException("enrollment_expired")}
            val details=snapshot()
            if(details.bool("setup_required"))return@exclusive false
            val keyId=details.string("key_id");val publicKey=details.string("signing_public")
            check(keyId.isNotBlank()&&publicKey.isNotBlank()) {"invalid_server_response"}
            app.vault.update {it.copy(expectedKeyId=keyId)}
            if(state.pairingSecret!=null && details.string("ciphertext").isNotBlank()) {
                val bundle=KeyCrypto.openPairing(pairingCode(),details.string("ciphertext"))
                check(bundle.signingPublic==publicKey&&KeyCrypto.hash(KeyCrypto.masterKey(bundle.key))==keyId) {"key_mismatch"}
                app.vault.importBundle(bundle)
            }
            val loaded=app.vault.read()
            if(loaded.masterKey==null || loaded.signingPrivate==null)return@exclusive false
            val bundle=app.vault.bundle()
            check(bundle.ownerId==loaded.ownerId&&bundle.origin==serverOrigin(loaded)&&bundle.signingPublic==publicKey&&KeyCrypto.hash(KeyCrypto.masterKey(bundle.key))==keyId) {"key_mismatch"}
            if(details.string("state")=="active")commit(details) else finish(details,false)
            true
        }
        if(complete)activated()
        return complete
    }
    private suspend fun finish(details:JsonObject,initialize:Boolean) {
        val state=app.vault.read();val bundle=app.vault.bundle()
        check(bundle.ownerId==state.ownerId&&bundle.origin==app.api.origin) {"key_mismatch"}
        val keyId=KeyCrypto.hash(KeyCrypto.masterKey(bundle.key))
        val signature=KeyCrypto.sign(bundle.signingPrivate,details.string("signing_message")+":"+keyId+":"+bundle.signingPublic)
        val result=app.api.request(if(initialize)"/api/v1/enrollment/initialize"else"/api/v1/enrollment/complete",buildJsonObject {put("key_id",keyId);put("signing_public",bundle.signingPublic);put("signature",signature)},pending=true)
        check(result.string("key_id")==keyId) {"key_mismatch"}
        commit(result)
    }
    private fun commit(result:JsonObject) {
        val state=app.vault.read();check(result.string("owner_id")==state.ownerId&&result.string("device_id")==state.deviceId) {"invalid_server_response"}
        app.vault.update {it.copy(active=true,expectedKeyId=result.string("key_id"),enrollmentId=null,enrollmentExpires=0,pairingSecret=null)}
        check(app.vault.ready());app.session.value=true
    }
    private suspend fun activated() {
        val state=app.vault.read()
        if(!app.vault.ready())return
        if(app.repository.dao.get("device:"+state.deviceId)==null)app.repository.edit("device",state.deviceId!!,buildJsonObject {put("name",android.os.Build.MODEL)})
        SyncWorker.schedule(app);app.sync.run()
    }
    fun pairingCode():PairingCode {
        val state=app.vault.read();check(!state.active&&state.deviceId!=null&&state.ownerId!=null&&state.enrollmentId!=null) {"login_required"}
        check(state.enrollmentExpires>System.currentTimeMillis()) {"enrollment_expired"}
        val updated=if(state.pairingSecret==null)app.vault.update {it.copy(pairingSecret=KeyCrypto.encode(KeyCrypto.bytes()))}else state
        return KeyCrypto.validatePairing(PairingCode(ownerId=updated.ownerId!!,origin=serverOrigin(updated),deviceId=updated.deviceId!!,requestId=updated.enrollmentId!!,secret=updated.pairingSecret!!,expiresAt=updated.enrollmentExpires),updated.ownerId,serverOrigin(updated))
    }
    fun parsePairing(value:String):PairingCode {
        require(value.toByteArray().size<=4096) {"invalid_pairing_code"}
        val state=app.vault.read();check(app.vault.ready(state)) {"login_and_key_required"}
        return KeyCrypto.validatePairing(KeyCrypto.json.decodeFromString<PairingCode>(value),state.ownerId!!,serverOrigin(state))
    }
    suspend fun approvePairing(code:PairingCode) {
        val state=app.vault.read();check(app.vault.ready(state)) {"login_and_key_required"}
        KeyCrypto.validatePairing(code,state.ownerId!!,serverOrigin(state))
        val details=app.api.request("/api/v1/enrollments/"+code.requestId)
        check(details.string("device_id")==code.deviceId && details.string("owner_id")==code.ownerId && details.long("expires_at")==code.expiresAt) {"pairing_mismatch_or_expired"}
        val ciphertext=KeyCrypto.sealPairing(code,app.vault.bundle())
        val signature=app.vault.signature(details.string("signing_message")+":"+KeyCrypto.hash(ciphertext))
        app.api.request("/api/v1/enrollments/"+code.requestId+"/approve",buildJsonObject {put("ciphertext",ciphertext);put("signature",signature)})
    }
    suspend fun cancelEnrollment() {
        if(app.vault.read().deviceToken!=null) {
            try {app.api.request("/api/v1/enrollment/cancel",JsonObject(emptyMap()),pending=true)}
            catch(error:ApiError) {if(error.status!=401&&error.status!=410)throw error}
        }
        app.vault.update {it.copy(active=false,deviceToken=null,deviceId=null,enrollmentId=null,enrollmentExpires=0,pairingSecret=null,credentialOrigin=null)}
    }
}

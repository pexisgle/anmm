package dev.pexisgle.anmm

import androidx.room.withTransaction
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

class QueuedMcpController(private val app: AnmmApplication) {
    val information=MutableStateFlow<JsonObject?>(null)
    private val mutex=Mutex()
    private var privateKey: String?=null
    private var keyToken: String?=null
    private var keyId: String?=null
    internal fun validateConfig(config: JsonObject): String {
        val state=app.vault.read();check(app.vault.ready(state)) { "login_and_key_required" }
        require(KeyCrypto.hash(KeyCrypto.decode(config.string("public_key")))==config.string("key_id")) { "queue_key_mismatch" }
        require(config.long("revision")>0 && (config["enabled"] as? JsonPrimitive)?.booleanOrNull!=null) { "invalid_queue_config" }
        require(KeyCrypto.verify(state.signingPublic!!,QueueCrypto.keyMessage(serverOrigin(state),state.ownerId!!,state.expectedKeyId!!,config),config.string("signature"))) { "signature_invalid" }
        if(keyToken==state.deviceToken && keyId==config.string("key_id") && privateKey!=null)return privateKey!!
        val wrapped=KeyCrypto.open(app.vault.requireKey(),state.expectedKeyId!!,state.ownerId!!,"queue-key",config.string("key_id"),1,config.string("key_id"),config["wrapped_private"]!!.jsonObject)
        require(wrapped.string("public_key")==config.string("public_key")) { "queue_key_mismatch" }
        QueueCrypto.validatePair(wrapped.string("private_key"),wrapped.string("public_key"))
        privateKey=wrapped.string("private_key");keyToken=state.deviceToken;keyId=config.string("key_id")
        return privateKey!!
    }
    internal suspend fun ready(): Boolean {
        val config=app.repository.dao.meta("queue-config")?.let {KeyCrypto.json.parseToJsonElement(it) as? JsonObject} ?: return false
        validateConfig(config);return config.bool("enabled")
    }
    internal fun validateClaim(claim: JsonObject,config: JsonObject): JsonObject {
        val state=app.vault.read();val now=System.currentTimeMillis();ContentValidation.id(claim.string("operation_id"))
        require(claim.string("lease_token").matches(Regex("[A-Za-z0-9_-]{43}")) && claim.string("key_id")==config.string("key_id")) { "invalid_queue_claim" }
        require(claim.long("created_at")>0 && claim.long("expires_at")-claim.long("created_at")==7L*86400000 && claim.long("expires_at")>now && claim.long("lease_until")>now && claim.long("lease_until")<=now+300000+60000) { "invalid_queue_claim" }
        require(claim.long("epoch") in 0..9007199254740991L) { "invalid_queue_claim" }
        val scopes=claim["scopes"]!!.jsonArray.map {it.jsonPrimitive.content}
        require(scopes==scopes.distinct().sorted() && "anmm:write" in scopes && scopes.all {it in setOf("anmm:read","anmm:write")}) { "invalid_queue_claim" }
        val value=QueueCrypto.open(validateConfig(config),serverOrigin(state),state.ownerId!!,claim)
        try {
            require(value.string("tool") in McpArguments.writes) { "unsupported_tool" }
            return buildJsonObject {put("tool",value.string("tool"));put("args",McpArguments.parse(value.string("tool"),value["args"]!!.jsonObject))}
        }catch(error: Exception) {throw IllegalArgumentException("invalid_queue_operation",error)}
    }
    internal suspend fun rejectInvalidClaim(claim: JsonObject,error: Exception) {
        // Only payload failures qualify: registration and lease metadata must already be validated.
        if(error.message !in setOf("queue_decryption_failed","invalid_queue_operation"))throw error
        val status=app.api.request("/api/v1/queue/finish",buildJsonObject {
            put("operation_id",claim.string("operation_id"));put("lease_token",claim.string("lease_token"))
            put("result",buildJsonObject {put("isError",true);put("error",error.message!!)})
        })
        if(status.bool("has_more"))SyncWorker.now(app)
        throw error
    }
    internal suspend fun savePage(info: JsonObject?,claim: JsonObject?) {
        val dao=app.repository.dao
        if(info!=null) {
            val config=info["config"] ?: error("invalid_queue_config")
            dao.putMeta(SyncMeta("queue-config",config.toString()));information.value=info
        }
        if(claim!=null) {
            dao.putMeta(SyncMeta("queue-claim",claim.toString()))
            dao.putMeta(SyncMeta("queue-grant:${claim.string("operation_id")}",claim.toString()))
        }
    }
    internal suspend fun prepare() = app.sync.exclusive {
        val dao=app.repository.dao;val cached=dao.meta("queue-config") ?: return@exclusive
        val config=KeyCrypto.json.parseToJsonElement(cached) as? JsonObject
        if(config!=null) {validateConfig(config);return@exclusive}
        val state=app.vault.read();check(app.vault.ready(state)) { "login_and_key_required" }
        val (privateValue,publicValue)=QueueCrypto.keys();val id=KeyCrypto.hash(KeyCrypto.decode(publicValue))
        val wrapped=KeyCrypto.seal(app.vault.requireKey(),state.expectedKeyId!!,state.ownerId!!,"queue-key",id,1,id,buildJsonObject {put("private_key",privateValue);put("public_key",publicValue)})
        val input=buildJsonObject {put("key_id",id);put("public_key",publicValue);put("wrapped_private",wrapped)}
        val signature=KeyCrypto.sign(state.signingPrivate!!,QueueCrypto.keyMessage(serverOrigin(state),state.ownerId,state.expectedKeyId,input))
        val registered=app.api.request("/api/v1/queue/keys",input.with("signature" to JsonPrimitive(signature)))["config"]!!.jsonObject
        check(app.vault.ready() && app.vault.read().deviceToken==state.deviceToken) { "login_and_key_required" }
        validateConfig(registered);dao.putMeta(SyncMeta("queue-config",registered.toString()))
        information.value=buildJsonObject {put("config",registered);put("pending",0);put("operations",JsonArray(emptyList()))}
    }
    internal suspend fun drain(): Boolean = mutex.withLock {
        val dao=app.repository.dao;val encoded=dao.meta("queue-claim") ?: return@withLock true
        val claim=KeyCrypto.json.parseToJsonElement(encoded).jsonObject
        val id=claim.string("operation_id");val state=app.vault.read();check(app.vault.ready(state)) { "login_and_key_required" }
        if(claim.long("lease_until")<=System.currentTimeMillis()) {
            app.sync.exclusive {
                check(app.vault.ready() && app.vault.read().deviceToken==state.deviceToken) { "login_and_key_required" }
                app.repository.db.withTransaction {
                    if(dao.pendingOperation(id)!=null)app.repository.discardQueued(id,useBackup=true)
                    dao.removeMeta("queue-claim");dao.removeMeta("queue-grant:$id");dao.removeMeta("queue-before:$id")
                }
            }
            if((information.value?.long("pending")?:0)>0)SyncWorker.now(app)
            return@withLock true
        }
        val config=KeyCrypto.json.parseToJsonElement(dao.meta("queue-config")!!).jsonObject
        val request=validateClaim(claim,config)
        if(dao.operation(id)?.state=="queue_lost")dao.removeOperation(id)
        val result=McpExecutor(app).executeQueued(id,request.string("tool"),request["args"]!!.jsonObject,claim["scopes"]!!.jsonArray.map {it.jsonPrimitive.content},claim.long("epoch"))
        check(app.vault.ready() && app.vault.read().deviceToken==state.deviceToken) { "login_and_key_required" }
        val status=try {app.api.request("/api/v1/queue/finish",buildJsonObject {put("operation_id",id);put("lease_token",claim.string("lease_token"));put("result",result)})}
        catch(error: ApiError) {
            if(error.status!=409)throw error
            app.sync.exclusive {
                check(app.vault.ready() && app.vault.read().deviceToken==state.deviceToken) { "login_and_key_required" }
                val reconciled=app.sync.runLocked(executeCommands=false)
                if(reconciled&&dao.pendingOperation(id)==null) {dao.removeMeta("queue-grant:$id");dao.removeMeta("queue-before:$id")}
                dao.removeMeta("queue-claim")
            }
            return@withLock false
        }
        app.sync.exclusive {
            check(app.vault.ready() && app.vault.read().deviceToken==state.deviceToken) { "login_and_key_required" }
            app.repository.db.withTransaction {
                if(status.string("status") in setOf("failed","cancelled","expired"))app.repository.discardQueued(id,useBackup=true)
                dao.removeMeta("queue-claim")
                if(status.string("status")!="queued") {dao.removeMeta("queue-grant:$id");dao.removeMeta("queue-before:$id")}
            }
        }
        // Continue via the durable worker, without recursively entering sync's coalescer.
        if(status.string("status")=="queued") {SyncWorker.queueRetry(app);return@withLock false}
        if(status.bool("has_more"))SyncWorker.now(app)
        true
    }
    suspend fun refresh() = app.sync.exclusive {refreshLocked()}
    private suspend fun refreshLocked() {
        val state=app.vault.read();check(app.vault.ready(state)) { "login_and_key_required" }
        val config=app.api.request("/api/v1/queue/config")["config"] ?: JsonNull
        if(config is JsonObject)validateConfig(config)
        val result=app.api.request("/api/v1/queue/operations")
        check(app.vault.ready() && app.vault.read().deviceToken==state.deviceToken) { "login_and_key_required" }
        information.value=result.with("config" to config)
        app.repository.dao.putMeta(SyncMeta("queue-config",config.toString()))
    }
    suspend fun setEnabled(enabled: Boolean) = app.sync.exclusive {
        val config=information.value?.get("config") as? JsonObject ?: return@exclusive
        val state=app.vault.read();val message=QueueCrypto.settingMessage(serverOrigin(state),state.ownerId!!,config.string("key_id"),config.long("revision"),enabled)
        val result=app.api.request("/api/v1/queue/settings",buildJsonObject {put("enabled",enabled);put("revision",config.long("revision"));put("signature",KeyCrypto.sign(state.signingPrivate!!,message))})
        val updated=result["config"]!!.jsonObject;validateConfig(updated)
        check(app.vault.ready() && app.vault.read().deviceToken==state.deviceToken) { "login_and_key_required" }
        app.repository.dao.putMeta(SyncMeta("queue-config",updated.toString()));refreshLocked();SyncWorker.now(app)
    }
    suspend fun cancel(id: String) = app.sync.exclusive {app.api.request("/api/v1/queue/cancel",buildJsonObject {put("operation_id",id)});refreshLocked();SyncWorker.now(app)}
    internal fun clear() {privateKey=null;keyToken=null;keyId=null;information.value=null}
}

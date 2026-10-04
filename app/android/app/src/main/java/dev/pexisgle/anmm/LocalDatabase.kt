package dev.pexisgle.anmm

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow
import net.zetetic.database.Logger
import net.zetetic.database.NoopTarget
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Entity(tableName = "records") data class LocalRecord(@PrimaryKey val recordKey: String, val kind: String, val id: String, val json: String, val serverVersion: Long = 0)
@Entity(tableName = "outbox") data class PendingMutation(@PrimaryKey val recordKey: String, val kind: String, val id: String, val operationId: String, val json: String, val baseVersion: Long, val conflictJson: String? = null, val conflictVersion: Long? = null, @ColumnInfo(defaultValue = "'[]'") val commandsJson: String = "[]", val envelopeJson: String? = null)
@Entity(tableName = "answers") data class PendingAnswer(@PrimaryKey val id: String, val selected: String, val text: String?)
@Entity(tableName = "sync_meta") data class SyncMeta(@PrimaryKey val key: String, val value: String)
@Entity(tableName = "executed_commands") data class ExecutedCommand(@PrimaryKey val id: String)
// Content and results live only in the SQLCipher database. Request arguments are never persisted.
@Entity(tableName = "mcp_operations") data class McpOperation(@PrimaryKey val operationId: String, val tool: String, val inputHash: String, val outputResult: String, val state: String, val mutationId: String? = null)
@Dao interface LocalDao {
    @Query("SELECT * FROM records ORDER BY recordKey") fun observeAll(): Flow<List<LocalRecord>>
    @Query("SELECT * FROM outbox") fun observeOutbox(): Flow<List<PendingMutation>>
    @Query("SELECT * FROM answers") fun observeAnswers(): Flow<List<PendingAnswer>>
    @Query("SELECT * FROM records WHERE kind=:kind ORDER BY recordKey") fun observe(kind: String): Flow<List<LocalRecord>>
    @Query("SELECT * FROM records WHERE kind=:kind") suspend fun list(kind: String): List<LocalRecord>
    @Query("SELECT * FROM records WHERE recordKey=:key") suspend fun get(key: String): LocalRecord?
    @Query("DELETE FROM records WHERE recordKey=:key") suspend fun removeRecord(key: String)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(row: LocalRecord)
    @Query("SELECT * FROM outbox WHERE recordKey=:key") suspend fun pending(key: String): PendingMutation?
    @Query("SELECT * FROM outbox WHERE operationId=:id") suspend fun pendingOperation(id: String): PendingMutation?
    @Query("SELECT * FROM mcp_operations WHERE operationId=:id") suspend fun operation(id: String): McpOperation?
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun putOperation(row: McpOperation)
    @Query("UPDATE mcp_operations SET state=:state WHERE mutationId=:id") suspend fun operationState(id: String, state: String)
    @Query("DELETE FROM mcp_operations WHERE operationId=:id") suspend fun removeOperation(id: String)
    // Keep operation IDs/hashes for deduplication while dropping saved results
    // that contain a retired record (including multi-record list/search results).
    @Query("UPDATE mcp_operations SET outputResult='{\"isError\":true,\"error\":\"result_expired\"}',state='completed' WHERE instr(outputResult,:recordId)>0") suspend fun eraseOperationResults(recordId: String)
    @Query("DELETE FROM mcp_operations") suspend fun clearOperations()
    @Query("SELECT * FROM outbox WHERE conflictJson IS NULL LIMIT 50") suspend fun pendingBatch(): List<PendingMutation>
    @Query("SELECT * FROM outbox WHERE conflictJson IS NOT NULL") fun conflicts(): Flow<List<PendingMutation>>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putPending(row: PendingMutation)
    @Query("DELETE FROM outbox WHERE operationId=:operation") suspend fun removePending(operation: String)
    @Query("DELETE FROM outbox WHERE recordKey=:key") suspend fun removePendingKey(key: String)
    @Query("SELECT * FROM answers") suspend fun answers(): List<PendingAnswer>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putAnswer(row: PendingAnswer)
    @Query("DELETE FROM answers WHERE id=:id") suspend fun removeAnswer(id: String)
    @Query("SELECT value FROM sync_meta WHERE `key`=:key") suspend fun meta(key: String): String?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putMeta(row: SyncMeta)
    @Query("DELETE FROM sync_meta WHERE `key`=:key") suspend fun removeMeta(key: String)
    @Query("SELECT EXISTS(SELECT 1 FROM executed_commands WHERE id=:id)") suspend fun executed(id: String): Boolean
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun markExecuted(row: ExecutedCommand)
    @Query("DELETE FROM records") suspend fun clearRecords()
    @Query("DELETE FROM outbox") suspend fun clearOutbox()
    @Query("DELETE FROM answers") suspend fun clearAnswers()
    @Query("DELETE FROM sync_meta") suspend fun clearMeta()
    @Query("DELETE FROM executed_commands") suspend fun clearCommands()
}
@Database(entities = [LocalRecord::class, PendingMutation::class, PendingAnswer::class, SyncMeta::class, ExecutedCommand::class, McpOperation::class], version = 1, exportSchema = false)
abstract class LocalDatabase : RoomDatabase() {
    abstract fun dao(): LocalDao
    companion object {
        @Synchronized fun open(context: Context, name: String = "anmm-e2ee.db"): LocalDatabase {
            val vault = KeyVault(context)
            val stored = vault.read().databaseKey
            check(stored != null || !context.getDatabasePath(name).exists()) { "database_key_unavailable" }
            val password = stored ?: vault.update { it.copy(databaseKey = KeyCrypto.encode(KeyCrypto.bytes())) }.databaseKey!!
            System.loadLibrary("sqlcipher")
            Logger.setTarget(NoopTarget())
            return Room.databaseBuilder(context, LocalDatabase::class.java, name)
                .openHelperFactory(SupportOpenHelperFactory(password.toByteArray(Charsets.UTF_8)))
                .build()
        }
    }
}

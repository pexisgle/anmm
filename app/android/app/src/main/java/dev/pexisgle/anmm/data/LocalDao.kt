package dev.pexisgle.anmm.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface LocalDao {
    @Query(
        """SELECT r.* FROM records r JOIN record_index i ON r.recordKey = i.recordKey
    WHERE i.kind = 'notification' AND i.sourceDeviceId = :deviceId AND i.sourceKey = :sourceKey
    ORDER BY r.recordKey LIMIT 1"""
    )
    suspend fun notification(deviceId: String, sourceKey: String): LocalRecord?

    @Query(
        """SELECT r.* FROM records r JOIN record_index i ON r.recordKey = i.recordKey
    WHERE i.kind = 'notification' AND i.sourceDeviceId = :deviceId
    AND i.sourcePackage != :ownPackage
    AND i.alive = 1 AND i.dismissed = 0 AND i.sourceKey NOT IN (:activeKeys)
    ORDER BY r.recordKey"""
    )
    suspend fun removedNotifications(
        deviceId: String,
        ownPackage: String,
        activeKeys: List<String>,
    ): List<LocalRecord>

    @Transaction
    suspend fun refreshTimeIndexes(now: Long, today: Long) {
        updateDueToday(today)
        updatePendingQuestions(now)
    }

    @Query(
        """UPDATE record_index SET dueToday = (dueAt IS NOT NULL AND dueAt <= :today)
    WHERE kind = 'task' AND dueToday != (dueAt IS NOT NULL AND dueAt <= :today)"""
    )
    suspend fun updateDueToday(today: Long)

    @Query(
        """UPDATE record_index SET pendingQuestion = (status = 'pending' AND (expiresAt IS NULL OR expiresAt > :now))
    WHERE kind = 'question' AND pendingQuestion != (status = 'pending' AND (expiresAt IS NULL OR expiresAt > :now))"""
    )
    suspend fun updatePendingQuestions(now: Long)

    /**
     * Open tasks in the same order as [page]: due today or overdue, undated urgent/high, dated
     * later, then undated normal/low. Oldest first within a priority. [today] is the end of today,
     * passed in because the stored dueToday flag can be stale when no screen refreshes it.
     */
    @Query(
        """SELECT r.* FROM records r JOIN record_index i ON r.recordKey = i.recordKey
    WHERE i.kind = 'task' AND i.alive = 1 AND i.complete = 0
    ORDER BY CASE WHEN i.dueAt <= :today THEN 0 WHEN i.dueAt IS NULL AND i.priority >= 2 THEN 1
    WHEN i.dueAt IS NOT NULL THEN 2 ELSE 3 END,
    i.dueAt, i.priority DESC, i.taskTime, r.recordKey"""
    )
    suspend fun tasksForNotice(today: Long): List<LocalRecord>

    @Query(
        """SELECT r.* FROM records r JOIN record_index i ON r.recordKey = i.recordKey
    LEFT JOIN answers a ON a.id = r.id
    WHERE i.kind = 'question' AND i.alive = 1
    AND ((i.status = 'pending' AND (i.expiresAt IS NULL OR i.expiresAt > :now)) OR a.id IS NOT NULL)
    ORDER BY r.recordKey"""
    )
    suspend fun questionsForNotice(now: Long): List<LocalRecord>

    @Query(
        """SELECT r.* FROM records r JOIN record_index i ON i.recordKey = r.recordKey
LEFT JOIN answers a ON i.kind = 'question' AND a.id = r.id
WHERE i.alive = 1 AND (i.kind != 'alarm' OR i.deviceId = :deviceId)
AND i.kind = :kind
AND (:reportDate IS NULL OR i.reportDate = :reportDate)
AND (:search = '' OR instr(i.title, :search) > 0 OR instr(i.body, :search) > 0 OR instr(i.notes, :search) > 0 OR instr(i.url, :search) > 0 OR instr(i.appName, :search) > 0 OR instr(i.packageName, :search) > 0 OR instr(i.summary, :search) > 0 OR instr(i.reportDate, :search) > 0 OR instr(i.bodyMarkdown, :search) > 0)
AND CASE i.kind
WHEN 'task' THEN CASE :filter
WHEN 0 THEN i.complete = 0 WHEN 1 THEN i.complete = 0 AND i.dueToday = 1
WHEN 2 THEN i.complete = 0 AND i.priority >= 2 WHEN 3 THEN i.complete = 1 ELSE 1 END
WHEN 'notification' THEN CASE :filter WHEN 1 THEN i.dismissed = 0 WHEN 2 THEN i.dismissed = 1 ELSE 1 END
WHEN 'question' THEN CASE :filter WHEN 0 THEN (i.pendingQuestion = 1) OR a.id IS NOT NULL
WHEN 1 THEN i.status = 'answered' AND a.id IS NULL
WHEN 2 THEN NOT (i.pendingQuestion = 1) AND i.status != 'answered' ELSE 1 END
WHEN 'report' THEN CASE :filter WHEN 1 THEN i.severity = 'high' WHEN 2 THEN i.severity = 'normal' WHEN 3 THEN i.severity = 'low' ELSE 1 END
WHEN 'alarm' THEN CASE :filter WHEN 1 THEN i.enabled = 1 WHEN 2 THEN i.enabled = 0 ELSE 1 END
ELSE 1 END
ORDER BY
CASE WHEN i.kind = 'task' THEN i.complete END ASC,
CASE WHEN i.kind = 'task' AND i.complete = 0 THEN CASE WHEN i.dueToday = 1 THEN 0
WHEN i.dueAt IS NULL AND i.priority >= 2 THEN 1 WHEN i.dueAt IS NOT NULL THEN 2 ELSE 3 END END ASC,
CASE WHEN i.kind = 'task' AND i.complete = 0 THEN i.dueAt END ASC,
CASE WHEN i.kind = 'task' AND i.complete = 0 THEN i.priority END DESC,
CASE WHEN i.kind = 'task' AND i.complete = 0 THEN i.taskTime END ASC,
CASE WHEN i.kind = 'task' AND i.complete = 1 THEN i.taskTime END DESC,
CASE WHEN i.kind = 'alarm' THEN i.enabled END DESC,
CASE WHEN i.kind = 'alarm' THEN i.nextAlarmAt END ASC,
CASE WHEN i.kind NOT IN ('task', 'alarm') THEN i.sortTime END DESC, r.recordKey ASC"""
    )
    fun page(
        kind: String,
        deviceId: String,
        filter: Int,
        search: String,
        reportDate: String?,
    ): androidx.paging.PagingSource<Int, LocalRecord>

    @Query(
        """SELECT i.kind, SUM(CASE WHEN i.kind = 'task' THEN NOT i.complete
    WHEN i.kind = 'question' THEN (i.status = 'pending' AND (i.expiresAt IS NULL OR i.expiresAt > :now)) OR a.id IS NOT NULL ELSE 1 END) AS total
    FROM records r JOIN record_index i ON i.recordKey = r.recordKey
LEFT JOIN answers a ON i.kind = 'question' AND a.id = r.id WHERE i.alive = 1 AND (i.kind != 'alarm' OR i.deviceId = :deviceId)
GROUP BY i.kind"""
    )
    fun counts(deviceId: String, now: Long): Flow<List<RecordCount>>

    @Query(
        """SELECT COALESCE(SUM(NOT complete), 0) AS open,
    COALESCE(SUM(NOT complete AND dueAt <= :today), 0) AS today,
    COALESCE(SUM(NOT complete AND priority >= 2), 0) AS high
    FROM record_index WHERE kind = 'task' AND alive = 1"""
    )
    fun taskCounts(today: Long): Flow<TaskCounts>

    @Query(
        """SELECT r.* FROM records r JOIN record_index i ON r.recordKey = i.recordKey
    WHERE i.alive = 1 AND (i.kind != 'alarm' OR i.deviceId = :deviceId)
AND i.kind = :kind AND r.id IN (:ids)"""
    )
    fun selection(kind: String, deviceId: String, ids: List<String>): Flow<List<LocalRecord>>

    @Transaction
    suspend fun refreshAlarmIndexes(now: Long) {
        for (index in alarmIndexes()) {
            val row = get(index.recordKey) ?: continue
            val data =
                dev.pexisgle.anmm.crypto.KeyCrypto.json.parseToJsonElement(row.json)
                    as kotlinx.serialization.json.JsonObject
            val next = dev.pexisgle.anmm.alarm.nextAlarmTime(data, 0, now) ?: Long.MAX_VALUE
            if (next != index.nextAlarmAt) updateAlarmIndex(index.recordKey, next)
        }
    }

    @Query("SELECT * FROM record_index WHERE kind = 'alarm'")
    suspend fun alarmIndexes(): List<RecordIndex>

    @Query("UPDATE record_index SET nextAlarmAt = :next WHERE recordKey = :key")
    suspend fun updateAlarmIndex(key: String, next: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertRecord(row: LocalRecord)

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertIndex(index: RecordIndex)

    @Query("SELECT * FROM records ORDER BY recordKey") fun observeAll(): Flow<List<LocalRecord>>

    @Query("SELECT * FROM outbox") fun observeOutbox(): Flow<List<PendingMutation>>

    @Query("SELECT recordKey FROM outbox") fun observePendingKeys(): Flow<List<String>>

    @Query("SELECT * FROM answers") fun observeAnswers(): Flow<List<PendingAnswer>>

    @Query("SELECT * FROM records WHERE kind=:kind ORDER BY recordKey")
    fun observe(kind: String): Flow<List<LocalRecord>>

    @Query("SELECT * FROM records WHERE kind=:kind")
    suspend fun list(kind: String): List<LocalRecord>

    @Query("SELECT * FROM records WHERE recordKey=:key") suspend fun get(key: String): LocalRecord?

    @Query("DELETE FROM records WHERE recordKey=:key") suspend fun removeRecord(key: String)

    @Transaction
    suspend fun put(row: LocalRecord) {
        val index = RecordIndex.from(row)
        insertRecord(row)
        insertIndex(index)
    }

    @Query("SELECT * FROM outbox WHERE recordKey=:key")
    suspend fun pending(key: String): PendingMutation?

    @Query("SELECT * FROM outbox WHERE operationId=:id")
    suspend fun pendingOperation(id: String): PendingMutation?

    @Query("SELECT * FROM outbox LIMIT 50") suspend fun pendingBatch(): List<PendingMutation>

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putPending(row: PendingMutation)

    @Query("DELETE FROM outbox WHERE operationId=:operation")
    suspend fun removePending(operation: String)

    @Query("DELETE FROM outbox WHERE recordKey=:key") suspend fun removePendingKey(key: String)

    @Query("SELECT * FROM answers") suspend fun answers(): List<PendingAnswer>

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putAnswer(row: PendingAnswer)

    @Query("DELETE FROM answers WHERE id=:id") suspend fun removeAnswer(id: String)

    @Query("SELECT value FROM sync_meta WHERE `key`=:key") suspend fun meta(key: String): String?

    @Query("SELECT value FROM sync_meta WHERE `key`=:key")
    fun observeMeta(key: String): Flow<String?>

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putMeta(row: SyncMeta)

    @Query("DELETE FROM sync_meta WHERE `key`=:key") suspend fun removeMeta(key: String)

    @Query("SELECT EXISTS(SELECT 1 FROM executed_commands WHERE id=:id)")
    suspend fun executed(id: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun markExecuted(row: ExecutedCommand)

    @Query("DELETE FROM records") suspend fun clearRecords()

    @Query("DELETE FROM outbox") suspend fun clearOutbox()

    @Query("DELETE FROM answers") suspend fun clearAnswers()

    @Query("DELETE FROM sync_meta") suspend fun clearMeta()

    @Query("DELETE FROM executed_commands") suspend fun clearCommands()
}

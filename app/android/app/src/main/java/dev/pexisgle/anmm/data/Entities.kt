package dev.pexisgle.anmm.data

import androidx.room.*

@Entity(tableName = "records")
data class LocalRecord(
    @PrimaryKey val recordKey: String,
    val kind: String,
    val id: String,
    val json: String,
    val serverVersion: Long = 0,
)

@Entity(tableName = "outbox")
data class PendingMutation(
    @PrimaryKey val recordKey: String,
    val kind: String,
    val id: String,
    val operationId: String,
    val json: String,
    val baseVersion: Long,
    val conflictJson: String? = null,
    val conflictVersion: Long? = null,
    @ColumnInfo(defaultValue = "'[]'") val commandsJson: String = "[]",
    val envelopeJson: String? = null,
)

@Entity(tableName = "answers")
data class PendingAnswer(@PrimaryKey val id: String, val selected: String, val text: String?)

@Entity(tableName = "sync_meta") data class SyncMeta(@PrimaryKey val key: String, val value: String)

@Entity(tableName = "executed_commands") data class ExecutedCommand(@PrimaryKey val id: String)

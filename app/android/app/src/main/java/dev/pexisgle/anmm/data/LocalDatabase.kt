package dev.pexisgle.anmm.data

import android.content.Context
import androidx.room.*
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import net.zetetic.database.Logger
import net.zetetic.database.NoopTarget
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Database(
    entities =
        [
            LocalRecord::class,
            RecordIndex::class,
            PendingMutation::class,
            PendingAnswer::class,
            SyncMeta::class,
            ExecutedCommand::class,
        ],
    version = 3,
    exportSchema = true,
)
abstract class LocalDatabase : RoomDatabase() {
    abstract fun dao(): LocalDao

    companion object {
        fun open(
            context: Context,
            name: String = "anmm-e2ee.db",
            vault: KeyVault,
        ): LocalDatabase =
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                // Room/Koin construct this factory synchronously. Only initialization bridges
                // to DataStore; key creation is serialized by its transaction, not a local lock.
                val password =
                    vault
                        .update {
                            check(
                                it.databaseKey != null || !context.getDatabasePath(name).exists()
                            ) {
                                "database_key_unavailable"
                            }
                            if (it.databaseKey != null) {
                                it
                            } else {
                                it.copy(databaseKey = KeyCrypto.encode(KeyCrypto.bytes()))
                            }
                        }
                        .databaseKey!!
                System.loadLibrary("sqlcipher")
                Logger.setTarget(NoopTarget())
                Room.databaseBuilder(context, LocalDatabase::class.java, name)
                    .openHelperFactory(
                        SupportOpenHelperFactory(password.toByteArray(Charsets.UTF_8))
                    )
                    .build()
            }
    }
}

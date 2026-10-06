package dev.pexisgle.anmm.data

import android.content.Context
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import dev.pexisgle.anmm.crypto.VaultSerializer
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** One owner per process; Koin shares each DataStore with every consumer. */
class LocalStores(
    context: Context,
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val directory = context.noBackupFilesDir
    val credentials =
        DataStoreFactory.create(
            serializer = VaultSerializer(),
            scope = scope,
            produceFile = { File(directory, "credentials.enc") },
        )
    val push =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(directory, "push.preferences_pb") },
        )
    val notices =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(directory, "notices.preferences_pb") },
        )
    val settings =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(directory, "settings.preferences_pb") },
        )

    companion object {
        val LOCATION_ENABLED = booleanPreferencesKey("location-enabled")
    }
}

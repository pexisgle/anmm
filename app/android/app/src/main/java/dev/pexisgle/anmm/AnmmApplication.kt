package dev.pexisgle.anmm

import android.app.Application
import dev.pexisgle.anmm.auth.AuthController
import dev.pexisgle.anmm.auth.SessionController
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.data.LocalDatabase
import dev.pexisgle.anmm.data.LocalStores
import dev.pexisgle.anmm.data.Repository
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.place.PlaceController
import dev.pexisgle.anmm.sync.*
import dev.pexisgle.anmm.ui.MainViewModel
import dev.pexisgle.anmm.validation.ContractValidation
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.workmanager.dsl.worker
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.startKoin
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module
import org.koin.dsl.onClose

class AnmmApplication : Application() {
    val stores: LocalStores
        get() = get()

    val vault: KeyVault
        get() = get()

    val repository: Repository
        get() = get()

    val api: Api
        get() = get()

    val sync: SyncController
        get() = get()

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val state: AppState
        get() = get()

    val places: PlaceController
        get() = get()

    val scheduler: SyncScheduler
        get() = get()

    val status
        get() = state.status

    val session
        get() = state.session

    val realtime
        get() = state.realtime

    val auth: AuthController by inject()
    val sessions: SessionController by inject()

    override fun onCreate() {
        super.onCreate()
        ContractValidation.loadSchemas = {
            assets.open("schemas.json").bufferedReader().use { it.readText() }
        }
        startKoin {
            androidContext(this@AnmmApplication)
            workManagerFactory()
            modules(
                module {
                    single { this@AnmmApplication }
                    single { LocalStores(androidContext(), scope) }
                    single { KeyVault(get<LocalStores>().credentials) }
                    single { LocalDatabase.open(androidContext(), vault = get()) }
                        .onClose { it?.close() }
                    single { Repository(get(), get()) }
                    single { Api(get()) }.onClose { it?.close() }
                    single { AppState() }
                    single { PlaceController(get()) }
                    single { DeviceEffects(get()) }
                    single {
                        PushRegistrationController(androidContext(), get(), get(), get(), get())
                    }
                    single { SyncScheduler(androidContext(), get(), get()) }
                    single { SyncController(get(), get(), get(), get(), get()) }
                    worker { params ->
                        SyncWorker(
                            androidContext(),
                            params.get(),
                            get(),
                            get(),
                            get(),
                            get(),
                            get(),
                        )
                    }
                    single { AuthController(get()) }
                    single { SessionController(get()) }
                    viewModelOf(::MainViewModel)
                }
            )
        }
        Notice.channels(this)
        scope.launch {
            session.value = vault.ready()
            status.value = if (session.value) "同期待ち" else "Googleでログインしてください"
            if (session.value) {
                scheduler.schedule()
                PushService.register(this@AnmmApplication)
            }
        }
        scope.launch {
            combine(
                    repository.db.invalidationTracker.createFlow("records", "answers"),
                    realtime,
                    session,
                ) { _, _, _ ->
                    Unit
                }
                .collect {
                    try {
                        Notice.refresh(this@AnmmApplication)
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                    }
                }
        }
    }
}

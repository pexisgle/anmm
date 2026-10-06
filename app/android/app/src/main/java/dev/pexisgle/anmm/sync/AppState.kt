package dev.pexisgle.anmm.sync

import kotlinx.coroutines.flow.MutableStateFlow

/** Shared observable state; Android components do not own the session or sync status. */
class AppState {
    val session = MutableStateFlow(false)
    val status = MutableStateFlow("準備中")
    val realtime = MutableStateFlow("同期待ち")
}

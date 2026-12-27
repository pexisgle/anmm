package dev.pexisgle.anmm

import android.app.*
import android.content.*
import androidx.core.app.RemoteInput
import dev.pexisgle.anmm.ui.absent
import dev.pexisgle.anmm.ui.questionPending
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "group-notice-dismiss") {
            Notice.refreshNotificationGroups(context)
            return
        }
        val app = context.applicationContext as AnmmApplication
        val pending = goAsync()
        app.scope.launch {
            try {
                if (!app.vault.ready()) return@launch
                val id = intent.getStringExtra("id") ?: return@launch
                when (intent.action) {
                    "complete" -> {
                        val row = app.repository.dao.get("task:$id") ?: return@launch
                        val data = app.repository.parsed(row)
                        if (data.absent("deleted_at") && data.absent("completed_at")) {
                            app.repository.edit(
                                "task",
                                id,
                                buildJsonObject { put("completed_at", System.currentTimeMillis()) },
                            )
                        }
                    }

                    "memo" ->
                        RemoteInput.getResultsFromIntent(intent)
                            ?.getCharSequence("text")
                            ?.toString()
                            ?.takeIf { it.isNotBlank() && it.length <= 16000 }
                            ?.let {
                                app.repository.edit(
                                    "memo",
                                    fields = buildJsonObject { put("body", it) },
                                )
                            }

                    "answer" -> {
                        val row = app.repository.dao.get("question:$id") ?: return@launch
                        if (!questionPending(app.repository.parsed(row))) return@launch
                        val text =
                            RemoteInput.getResultsFromIntent(intent)
                                ?.getCharSequence("text")
                                ?.toString()
                                ?.takeIf { it.isNotBlank() && it.length <= 16000 }
                        val option = intent.getStringExtra("option")
                        if (text != null || option != null) {
                            app.repository.answer(id, listOfNotNull(option), text)
                        }
                    }

                    // Explicit states, so a stale notification cannot flip the setting back.
                    "place-on",
                    "place-off" -> {
                        app.places.setEnabled(intent.action == "place-on")
                        return@launch
                    }

                    "restore" -> Unit

                    else -> return@launch
                }
                Notice.refresh(app)
                app.scheduler.request()
                // Finish after the local save; WorkManager owns network delivery/retries.
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                app.status.value = "操作を保存できませんでした"
            } finally {
                pending.finish()
            }
        }
    }
}

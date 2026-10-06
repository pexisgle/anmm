package dev.pexisgle.anmm

import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.with
import dev.pexisgle.anmm.ui.formatTime
import dev.pexisgle.anmm.ui.priorityLabel
import dev.pexisgle.anmm.ui.questionActions
import dev.pexisgle.anmm.ui.questionPending
import dev.pexisgle.anmm.ui.recordItems
import dev.pexisgle.anmm.ui.shouldCollectNotification
import dev.pexisgle.anmm.ui.taskDetails
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PresentationTest {
    @Test
    fun collectorSkipsOwnAndOngoingNotifications() {
        assertFalse(shouldCollectNotification("anmm", "anmm", false))
        assertFalse(shouldCollectNotification("mail", "anmm", true))
        assertTrue(shouldCollectNotification("mail", "anmm", false))
    }

    private fun task(
        id: String,
        due: Long?,
        priority: Int,
        complete: Boolean = false,
        deleted: Boolean = false,
    ): LocalRecord =
        LocalRecord(
            "task:$id",
            "task",
            id,
            buildJsonObject {
                    put("title", id)
                    put("priority", priority)
                    put("due_at", due?.let(::JsonPrimitive) ?: JsonNull)
                    put("completed_at", if (complete) JsonPrimitive(100L) else JsonNull)
                    put("deleted_at", if (deleted) JsonPrimitive(100L) else JsonNull)
                }
                .toString(),
        )

    @Test
    fun taskPresentationExcludesDeletedAndShowsDeadlineAndPriority() {
        val items = recordItems(listOf(task("soon", 50, 1), task("deleted", 0, 9, deleted = true)))
        assertEquals(listOf("soon"), items.map { it.id })
        assertEquals("至急", priorityLabel(9))
        assertEquals("期限: ${formatTime(50)}", taskDetails(items.first().data))
    }

    private fun question(count: Int, mode: String = "single", text: Boolean = false) =
        buildJsonObject {
            put("selection_mode", mode)
            put("allow_text", text)
            put(
                "options",
                JsonArray(
                    (1..count).map {
                        buildJsonObject {
                            put("id", "$it")
                            put("label", "選択肢$it")
                        }
                    }
                ),
            )
        }

    @Test
    fun questionActionsFitAndroidThreeButtonLimitAndKeepAllChoicesReachable() {
        for (count in 0..8) {
            for (mode in listOf("single", "multiple")) {
                for (text in listOf(false, true)) {
                    val result = questionActions(question(count, mode, text))
                    assertTrue(
                        result.choices.size +
                            (if (result.open) 1 else 0) +
                            (if (result.text) 1 else 0) <= 3
                    )
                    assertTrue(result.open || result.choices.size == count)
                    if (mode == "multiple") {
                        assertTrue(result.open)
                        assertTrue(result.choices.isEmpty())
                    }
                }
            }
        }
    }

    @Test
    fun expiredCancelledAndAnsweredQuestionsAreNotActionable() {
        val pending = buildJsonObject {
            put("status", "pending")
            put("expires_at", 200)
        }
        assertTrue(questionPending(pending, 199))
        assertFalse(questionPending(pending, 200))
        assertFalse(questionPending(pending.with("status" to JsonPrimitive("cancelled")), 100))
        assertFalse(questionPending(pending.with("status" to JsonPrimitive("answered")), 100))
        assertTrue(questionPending(pending.with("expires_at" to JsonNull), 1000))
    }
}

package dev.pexisgle.anmm

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Empty emulator only. UI callbacks are observed without sending any HTTP requests. */
@RunWith(AndroidJUnit4::class)
class McpQueueSettingsTest {
    @get:Rule val compose=createAndroidComposeRule<MainActivity>()
    @Test fun settingsDistinguishAcceptanceCompletionAndFailureAndOnlyPendingItemsCanBeCancelled() {
        val app=compose.activity.application as AnmmApplication
        check(!app.vault.ready())
        val active=mutableStateOf(true);var actions=0
        fun item(id: String,status: String,error: String="")=buildJsonObject {
            put("operation_id",id);put("tool","tasks.create");put("status",status);put("error",error)
        }
        try {
            app.queue.information.value=buildJsonObject {
                put("config",buildJsonObject {put("enabled",true)});put("pending",2)
                put("operations",buildJsonArray {add(item("queued-id","queued"));add(item("running-id","running"));add(item("completed-id","succeeded"));add(item("failed-id","failed","alarm_must_be_future"))})
            }
            compose.runOnUiThread {compose.activity.setContent {MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {McpQueueSettings(app.queue,active.value) {actions++}}
            }}}
            compose.onNodeWithTag("mcp-queue-enabled").assertIsOn()
            compose.onNodeWithTag("mcp-queue-count").assertTextEquals("実行待ち 2件")
            compose.onNodeWithText("操作の状態を見る").performScrollTo().performClick()
            for(text in listOf("TODOの操作 · 実行待ち","TODOの操作 · 実行中","TODOの操作 · 完了","TODOの操作 · 失敗","アラームの指定時刻を過ぎています。"))compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
            compose.onAllNodesWithText("キャンセル").assertCountEquals(2)
            compose.onAllNodesWithText("キャンセル")[0].performScrollTo().performClick();compose.runOnIdle {assertEquals(1,actions)}
            compose.runOnIdle {active.value=false}
            compose.onNodeWithTag("mcp-queue-enabled").assertIsNotEnabled()
            compose.onAllNodesWithText("キャンセル")[0].assertIsNotEnabled()
        }finally {compose.runOnIdle {app.queue.clear()}}
    }
}

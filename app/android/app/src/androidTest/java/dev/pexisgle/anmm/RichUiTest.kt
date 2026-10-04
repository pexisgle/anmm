package dev.pexisgle.anmm

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.espresso.Espresso
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class) class RichUiTest {
    @get:Rule val compose=createComposeRule()
    private fun record(kind: String,id: String,fields: JsonObject)=LocalRecord("$kind:$id",kind,id,JsonObject(nowFields()+fields).toString())
    private fun screenshot(name: String) {
        compose.waitForIdle();InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350,3000)
        val directory=File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null),"ui-validation").apply {mkdirs()}
        File(directory,"$name.png").outputStream().use {InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG,100,it)}
    }
    @Test fun tasksFilterSearchAndEditPriorityNotesAndDueDate() {
        val records=listOf(record("task","a",buildJsonObject {put("title","週末の予定を決める");put("notes","行きたい場所をメモしておく");put("url","https://example.com/週末");put("priority",3);put("due_at",System.currentTimeMillis()+3600000)}),record("task","b",buildJsonObject {put("title","気になる本を読む");put("priority",1);put("due_at",JsonNull)}),record("task","c",buildJsonObject {put("title","買い物を済ませる");put("completed_at",System.currentTimeMillis())}))
        var saved: JsonObject?=null
        compose.setContent {AnmmTheme(dark=false) {AnmmShell(Destination.TASK,"同期済み","リアルタイム接続",mapOf("task" to 2),remember {SnackbarHostState()},{},{}) {
            RecordsScreen(Destination.TASK,records,setOf("task:b"),emptySet(),null,{}, {_,data->saved=data},{},{_,_,_->})
        }}}
        compose.onNodeWithText("週末の予定を決める").performScrollTo().assertIsDisplayed();compose.onNodeWithText("リンクを開く").performScrollTo().assertIsDisplayed();compose.onNodeWithText("買い物を済ませる").assertDoesNotExist();screenshot("todo-light")
        compose.onNode(hasText("優先度：高") and hasClickAction()).performScrollTo().performClick();compose.onNodeWithText("気になる本を読む").assertDoesNotExist()
        compose.onNode(hasText("未完了") and hasClickAction()).performClick()
        compose.onNodeWithText("TODOを検索").performScrollTo().performTextInput("週末");compose.onNodeWithText("気になる本を読む").assertDoesNotExist()
        compose.onNodeWithText("週末の予定を決める").performScrollTo().performClick();compose.onNodeWithText("詳細・メモ").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("タイトル").performTextClearance();compose.onNodeWithText("タイトル").performTextInput("予定を友人と相談する")
        compose.onNodeWithText("リンク（任意）").performScrollTo().performTextReplacement("https://example.com/相談")
        Espresso.closeSoftKeyboard();compose.waitForIdle()
        compose.onNode(hasText("高",substring=false) and hasClickAction()).performScrollTo().assertIsDisplayed().performClick().assertIsSelected();screenshot("todo-editor")
        compose.onNodeWithText("変更を保存").performScrollTo().performClick()
        compose.runOnIdle {assertEquals("予定を友人と相談する",saved!!.string("title"));assertEquals(2L,saved!!.long("priority"));assertEquals("行きたい場所をメモしておく",saved!!.string("notes"));assertEquals("https://example.com/相談",saved!!.string("url"));assertNotNull(saved!!.timestamp("due_at"))}
    }
    @Test fun taskEditorRejectsUnsafeLinksAndCanRemoveAnExistingLink() {
        val task=RecordItem(record("task","linked",buildJsonObject {put("title","調べること");put("url","https://example.com")}),buildJsonObject {put("title","調べること");put("url","https://example.com")})
        var saved: JsonObject?=null
        compose.setContent {AnmmTheme {RecordEditor("task",task,{}, {saved=it})}}
        compose.onNodeWithText("リンク（任意）").performScrollTo().performTextReplacement("javascript:alert(1)")
        Espresso.closeSoftKeyboard();compose.waitForIdle()
        compose.onNodeWithText("変更を保存").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("リンク（任意）").performScrollTo().performTextClearance()
        Espresso.closeSoftKeyboard();compose.waitForIdle()
        compose.onNodeWithText("変更を保存").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitUntil(5000) {saved!=null}
        compose.runOnIdle {assertEquals(JsonNull,saved!!["url"])}
    }
    @Test fun multipleChoiceQuestionQueuesOneAnswerAndShowsPendingState() {
        val records=listOf(record("question","q",buildJsonObject {put("prompt","今日はどんな時間にしたいですか？");put("status","pending");put("allow_text",true);put("selection_mode","multiple");put("options",JsonArray(listOf("散歩する","読書する","ゆっくり休む").mapIndexed {index,label->buildJsonObject {put("id","$index");put("label",label)}}))}))
        var queued by mutableStateOf(emptySet<String>());var answer: List<String>?=null
        compose.setContent {AnmmTheme(dark=false) {Surface(Modifier.fillMaxSize()) {RecordsScreen(Destination.QUESTION,records,emptySet(),queued,"q",{},{_,_->},{},{id,selected,_->answer=selected;queued=setOf(id)})}}}
        compose.onNodeWithText("散歩する").performClick();compose.onNodeWithText("読書する").performClick();compose.onNodeWithText("回答を送信").performScrollTo().performClick()
        compose.onNodeWithText("回答を送信待ち").assertIsNotEnabled();compose.runOnIdle {assertEquals(listOf("0","1"),answer)};screenshot("question-answer")
    }
    @Test fun bottomBarOpensAlarmsAndEditorSavesPriorityAndOutputMode() {
        var destination by mutableStateOf(Destination.TASK);var saved: JsonObject?=null
        val rows=listOf(record("alarm","test",buildJsonObject {put("label","朝の準備");put("trigger_at",System.currentTimeMillis()+3600000);put("priority",2);put("alert_mode","auto");put("enabled",true);put("repeat_rule","daily")}))
        compose.setContent {AnmmTheme {AnmmShell(destination,"同期済み","未接続",emptyMap(),remember {SnackbarHostState()},{destination=it},{}) {RecordsScreen(destination,if(destination==Destination.ALARM)rows else emptyList(),emptySet(),emptySet(),null,{}, {_,data->saved=data},{},{_,_,_->})}}}
        compose.onNodeWithTag("nav-alarm").performClick()
        compose.onNodeWithTag("alarm-enabled-test").performScrollTo().performClick()
        compose.runOnIdle {assertFalse(saved!!.bool("enabled"))}
        compose.onNodeWithText("朝の準備").performScrollTo().performClick()
        compose.onNodeWithTag("alarm-mode-vibration").performScrollTo().performClick()
        compose.onNode(hasText("通常",substring=false) and hasClickAction()).performScrollTo().performClick().assertIsSelected()
        screenshot("alarms-editor")
        compose.onNodeWithText("変更を保存").performScrollTo().performClick()
        compose.runOnIdle {assertEquals("vibration",saved!!.string("alert_mode"));assertEquals(1L,saved!!.long("priority"));assertEquals("daily",saved!!.string("repeat_rule"))}
        compose.waitUntil(5000) {compose.onAllNodesWithTag("alarm-mode-vibration").fetchSemanticsNodes().isEmpty()}
        screenshot("alarms-list")
    }
    @Test fun reportsOpenReadableBodyAndDarkThemeMemosKeepJapanese() {
        val reports=listOf(record("report","r",buildJsonObject {put("title","一日のふりかえり");put("summary","今日の記録をまとめました。");put("severity","normal");put("report_date","2026-10-04");put("body_markdown","## できたこと\n- TODOをひとつ完了\n- メモでアイデアを残した\n\n## 明日のヒント\n無理のない予定から始めましょう。")}))
        var destination by mutableStateOf(Destination.REPORT);var focus by mutableStateOf<String?>(null)
        val memos=listOf(record("memo","m",buildJsonObject {put("body","週末のアイデア\nカフェで本を読む。\n歩いたことのない道を散歩する。")}),record("memo","n",buildJsonObject {put("body","あとで調べること\n気になっていた展示の開催日を確認。") }))
        compose.setContent {AnmmTheme(dark=true) {AnmmShell(destination,"同期済み","リアルタイム接続",emptyMap(),remember {SnackbarHostState()},{destination=it},{}) {
            RecordsScreen(destination,if(destination==Destination.REPORT)reports else memos,emptySet(),emptySet(),focus,{focus=null},{_,_->},{},{_,_,_->})
        }}}
        compose.onNodeWithText("一日のふりかえり").performClick();compose.onNodeWithText("できたこと").performScrollTo().assertIsDisplayed();screenshot("report-reader")
        Espresso.pressBack()
        compose.waitUntil(5000) {compose.onAllNodesWithText("できたこと").fetchSemanticsNodes().isEmpty()}
        compose.onNodeWithTag("nav-memo").performClick()
        compose.waitUntil(5000) {compose.onNodeWithTag("add-memo").isDisplayed()}
        screenshot("memos-dark");compose.onNodeWithTag("add-memo").performClick();compose.onNodeWithText("メモ本文").assertIsDisplayed()
    }
}

package dev.pexisgle.anmm

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.espresso.Espresso
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.data.LocalDatabase
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.PendingAnswer
import dev.pexisgle.anmm.data.bool
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.data.nowFields
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.ui.AnmmShell
import dev.pexisgle.anmm.ui.AnmmTheme
import dev.pexisgle.anmm.ui.Destination
import dev.pexisgle.anmm.ui.RecordEditor
import dev.pexisgle.anmm.ui.RecordItem
import dev.pexisgle.anmm.ui.RecordsScreen
import dev.pexisgle.anmm.ui.timestamp
import java.io.File
import kotlinx.serialization.json.*
import org.hamcrest.Matchers.containsString
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RichUiTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var database: LocalDatabase

    @Before
    fun openDatabase() {
        database =
            Room.inMemoryDatabaseBuilder(
                    InstrumentationRegistry.getInstrumentation().targetContext,
                    LocalDatabase::class.java,
                )
                .build()
    }

    @After
    fun closeDatabase() {
        database.close()
    }

    private fun record(kind: String, id: String, fields: JsonObject) =
        LocalRecord("$kind:$id", kind, id, JsonObject(nowFields() + fields).toString())

    private fun screenshot(name: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 3000)
        val directory =
            File(
                    InstrumentationRegistry.getInstrumentation()
                        .targetContext
                        .getExternalFilesDir(null),
                    "ui-validation",
                )
                .apply { mkdirs() }
        File(directory, "$name.png").outputStream().use {
            InstrumentationRegistry.getInstrumentation()
                .uiAutomation
                .takeScreenshot()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun restoringAnEditKeepsTheRecordIdentityAndDraft() {
        val row = record("task", "restore-task", buildJsonObject { put("title", "復元対象") })
        var savedId: String? = null
        var saved: JsonObject? = null
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            AnmmTheme {
                TestRecordsScreen(
                    database,
                    Destination.TASK,
                    listOf(row),
                    emptySet(),
                    emptySet(),
                    null,
                    {},
                    { id, fields ->
                        savedId = id
                        saved = fields
                    },
                    {},
                    { _, _, _ -> },
                )
            }
        }
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("復元対象").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("復元対象").performClick()
        compose.onNodeWithText("タイトル").performTextReplacement("編集中の下書き")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("編集中の下書き").assertExists()
        compose.onNodeWithText("変更を保存").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("restore-task", savedId)
            assertEquals("編集中の下書き", saved?.string("title"))
        }
    }

    @Test
    fun tasksFilterSearchAndEditPriorityNotesAndDueDate() {
        val records =
            listOf(
                record(
                    "task",
                    "a",
                    buildJsonObject {
                        put("title", "週末の予定を決める")
                        put("notes", "行きたい場所をメモしておく")
                        put("url", "https://example.com/週末")
                        put("priority", 3)
                        put("due_at", System.currentTimeMillis() + 3600000)
                    },
                ),
                record(
                    "task",
                    "b",
                    buildJsonObject {
                        put("title", "気になる本を読む")
                        put("priority", 1)
                        put("due_at", JsonNull)
                    },
                ),
                record(
                    "task",
                    "c",
                    buildJsonObject {
                        put("title", "買い物を済ませる")
                        put("completed_at", System.currentTimeMillis())
                    },
                ),
            )
        var saved: JsonObject? = null
        compose.setContent {
            AnmmTheme(dark = false) {
                AnmmShell(
                    Destination.TASK,
                    "同期済み",
                    "リアルタイム接続",
                    mapOf("task" to 2),
                    remember { SnackbarHostState() },
                    {},
                    {},
                ) {
                    TestRecordsScreen(
                        database,
                        Destination.TASK,
                        records,
                        setOf("task:b"),
                        emptySet(),
                        null,
                        {},
                        { _, data -> saved = data },
                        {},
                        { _, _, _ -> },
                    )
                }
            }
        }
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("週末の予定を決める").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("週末の予定を決める").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("リンクを開く").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("買い物を済ませる").assertDoesNotExist()
        screenshot("todo-light")
        compose.onNode(hasText("優先度：高") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("気になる本を読む").assertDoesNotExist()
        compose.onNode(hasText("未完了") and hasClickAction()).performClick()
        compose.onNodeWithText("TODOを検索").performScrollTo().performTextInput("週末")
        compose.onNodeWithText("気になる本を読む").assertDoesNotExist()
        compose.onNodeWithText("週末の予定を決める").performScrollTo().performClick()
        compose.onNodeWithText("詳細・メモ").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("タイトル").performTextClearance()
        compose.onNodeWithText("タイトル").performTextInput("予定を友人と相談する")
        compose
            .onNodeWithText("リンク（任意）")
            .performScrollTo()
            .performTextReplacement("https://example.com/相談")
        Espresso.closeSoftKeyboard()
        compose.waitForIdle()
        compose
            .onNode(hasText("高", substring = false) and hasClickAction())
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
            .assertIsSelected()
        screenshot("todo-editor")
        compose.onNodeWithText("変更を保存").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("予定を友人と相談する", saved!!.string("title"))
            assertEquals(2L, saved!!.long("priority"))
            assertEquals("行きたい場所をメモしておく", saved!!.string("notes"))
            assertEquals("https://example.com/相談", saved!!.string("url"))
            assertNotNull(saved!!.timestamp("due_at"))
        }
    }

    @Test
    fun taskEditorRejectsUnsafeLinksAndCanRemoveAnExistingLink() {
        val task =
            RecordItem(
                record(
                    "task",
                    "linked",
                    buildJsonObject {
                        put("title", "調べること")
                        put("url", "https://example.com")
                    },
                ),
                buildJsonObject {
                    put("title", "調べること")
                    put("url", "https://example.com")
                },
            )
        var saved: JsonObject? = null
        compose.setContent { AnmmTheme { RecordEditor("task", task, {}, { saved = it }) } }
        compose
            .onNodeWithText("リンク（任意）")
            .performScrollTo()
            .performTextReplacement("javascript:alert(1)")
        Espresso.closeSoftKeyboard()
        compose.waitForIdle()
        compose.onNodeWithText("変更を保存").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("リンク（任意）").performScrollTo().performTextClearance()
        Espresso.closeSoftKeyboard()
        compose.waitForIdle()
        compose
            .onNodeWithText("変更を保存")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        compose.waitUntil(5000) { saved != null }
        compose.runOnIdle { assertEquals(JsonNull, saved!!["url"]) }
    }

    @Test
    fun multipleChoiceQuestionQueuesOneAnswerAndShowsPendingState() {
        var records by
            mutableStateOf(
                listOf(
                    record(
                        "question",
                        "q",
                        buildJsonObject {
                            put("prompt", "今日はどんな時間にしたいですか？")
                            put("status", "pending")
                            put("allow_text", true)
                            put("selection_mode", "multiple")
                            put(
                                "options",
                                JsonArray(
                                    listOf("散歩する", "読書する", "ゆっくり休む").mapIndexed { index, label ->
                                        buildJsonObject {
                                            put("id", "$index")
                                            put("label", label)
                                        }
                                    }
                                ),
                            )
                        },
                    )
                )
            )
        var queued by mutableStateOf(emptySet<String>())
        var answer: List<String>? = null
        compose.setContent {
            AnmmTheme(dark = false) {
                Surface(Modifier.fillMaxSize()) {
                    TestRecordsScreen(
                        database,
                        Destination.QUESTION,
                        records,
                        emptySet(),
                        queued,
                        "q",
                        {},
                        { _, _ -> },
                        {},
                        { id, selected, text ->
                            answer = selected
                            queued = setOf(id)
                            // Repository.answer persists an answered row before sync acknowledges
                            // it.
                            val data =
                                KeyCrypto.json.parseToJsonElement(records.single().json).jsonObject
                            records =
                                listOf(
                                    record(
                                        "question",
                                        id,
                                        JsonObject(
                                            data +
                                                buildJsonObject {
                                                    put("status", "answered")
                                                    put(
                                                        "answer",
                                                        buildJsonObject {
                                                            put(
                                                                "selected_option_ids",
                                                                JsonArray(
                                                                    selected.map(::JsonPrimitive)
                                                                ),
                                                            )
                                                            put(
                                                                "text",
                                                                text?.let(::JsonPrimitive)
                                                                    ?: JsonNull,
                                                            )
                                                            put(
                                                                "answered_at",
                                                                System.currentTimeMillis(),
                                                            )
                                                        },
                                                    )
                                                }
                                        ),
                                    )
                                )
                        },
                    )
                }
            }
        }
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("散歩する").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("散歩する").performClick()
        compose.onNodeWithText("読書する").performClick()
        compose.onNodeWithText("回答を送信").performScrollTo().performClick()
        compose.onNodeWithText("回答を送信待ち").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("0", "1"), answer) }
        screenshot("question-answer")
    }

    @Test
    fun bottomBarOpensAlarmsAndEditorSavesPriorityAndOutputMode() {
        var destination by mutableStateOf(Destination.TASK)
        var saved: JsonObject? = null
        val rows =
            listOf(
                record(
                    "alarm",
                    "test",
                    buildJsonObject {
                        put("label", "朝の準備")
                        put("trigger_at", System.currentTimeMillis() + 3600000)
                        put("priority", 2)
                        put("alert_mode", "auto")
                        put("enabled", true)
                        put("repeat_rule", "daily")
                    },
                )
            )
        compose.setContent {
            AnmmTheme {
                AnmmShell(
                    destination,
                    "同期済み",
                    "未接続",
                    emptyMap(),
                    remember { SnackbarHostState() },
                    { destination = it },
                    {},
                ) {
                    TestRecordsScreen(
                        database,
                        destination,
                        if (destination == Destination.ALARM) rows else emptyList(),
                        emptySet(),
                        emptySet(),
                        null,
                        {},
                        { _, data -> saved = data },
                        {},
                        { _, _, _ -> },
                    )
                }
            }
        }
        compose.onNodeWithTag("nav-alarm").performClick()
        compose.waitUntil(5000) {
            compose.onAllNodesWithTag("alarm-enabled-test").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("alarm-enabled-test").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(saved!!.bool("enabled")) }
        compose.onNodeWithText("朝の準備").performScrollTo().performClick()
        compose.onNodeWithTag("alarm-mode-vibration").performScrollTo().performClick()
        compose
            .onNode(hasText("通常", substring = false) and hasClickAction())
            .performScrollTo()
            .performClick()
            .assertIsSelected()
        screenshot("alarms-editor")
        compose.onNodeWithText("変更を保存").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("vibration", saved!!.string("alert_mode"))
            assertEquals(1L, saved!!.long("priority"))
            assertEquals("daily", saved!!.string("repeat_rule"))
        }
        compose.waitUntil(5000) {
            compose.onAllNodesWithTag("alarm-mode-vibration").fetchSemanticsNodes().isEmpty()
        }
        screenshot("alarms-list")
    }

    @Test
    fun reportsOpenReadableBodyAndDarkThemeMemosKeepJapanese() {
        val reports =
            listOf(
                record(
                    "report",
                    "r",
                    buildJsonObject {
                        put("title", "一日のふりかえり")
                        put("summary", "今日の記録をまとめました。")
                        put("severity", "normal")
                        put("report_date", "2026-10-04")
                        put(
                            "body_markdown",
                            "## できたこと\n- TODOをひとつ完了\n- メモでアイデアを残した\n\n## 明日のヒント\n無理のない予定から始めましょう。",
                        )
                    },
                )
            )
        var destination by mutableStateOf(Destination.REPORT)
        var focus by mutableStateOf<String?>(null)
        val memos =
            listOf(
                record(
                    "memo",
                    "m",
                    buildJsonObject { put("body", "週末のアイデア\nカフェで本を読む。\n歩いたことのない道を散歩する。") },
                ),
                record("memo", "n", buildJsonObject { put("body", "あとで調べること\n気になっていた展示の開催日を確認。") }),
            )
        compose.setContent {
            AnmmTheme(dark = true) {
                AnmmShell(
                    destination,
                    "同期済み",
                    "リアルタイム接続",
                    emptyMap(),
                    remember { SnackbarHostState() },
                    { destination = it },
                    {},
                ) {
                    TestRecordsScreen(
                        database,
                        destination,
                        if (destination == Destination.REPORT) reports else memos,
                        emptySet(),
                        emptySet(),
                        focus,
                        { focus = null },
                        { _, _ -> },
                        {},
                        { _, _, _ -> },
                    )
                }
            }
        }
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("一日のふりかえり").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("一日のふりかえり").performClick()
        compose.onNodeWithTag("markdown-body").performScrollTo().assertIsDisplayed()
        Espresso.onView(withText(containsString("できたこと"))).check(matches(isDisplayed()))
        screenshot("report-reader")
        Espresso.pressBack()
        compose.waitUntil(5000) {
            compose.onAllNodesWithTag("markdown-body").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag("nav-memo").performClick()
        compose.waitUntil(5000) { compose.onNodeWithTag("add-memo").isDisplayed() }
        screenshot("memos-dark")
        compose.onNodeWithTag("add-memo").performClick()
        compose.onNodeWithText("メモ本文").assertIsDisplayed()
    }
}

/** UI fixtures use the same Room/Paging path as the app, without a list-only adapter. */
@Composable
private fun TestRecordsScreen(
    database: LocalDatabase,
    destination: Destination,
    rows: List<LocalRecord>,
    pending: Set<String>,
    pendingAnswers: Set<String>,
    focusId: String?,
    onFocusConsumed: () -> Unit,
    onSave: (String?, JsonObject) -> Unit,
    onDismissNotification: (LocalRecord) -> Unit,
    onAnswer: (String, List<String>, String?) -> Unit,
) {
    LaunchedEffect(rows, pendingAnswers) {
        database.withTransaction {
            database.dao().clearRecords()
            database.dao().clearAnswers()
            rows.forEach { database.dao().put(it) }
            pendingAnswers.forEach { database.dao().putAnswer(PendingAnswer(it, "[]", null)) }
        }
    }
    RecordsScreen(
        destination,
        database.dao(),
        "",
        pending,
        pendingAnswers,
        focusId,
        onFocusConsumed,
        onSave,
        onDismissNotification,
        onAnswer,
    )
}

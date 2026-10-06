package dev.pexisgle.anmm

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.data.*
import dev.pexisgle.anmm.ui.*
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PagingStateTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var db: LocalDatabase

    @Before
    fun setup() {
        db =
            Room.inMemoryDatabaseBuilder(
                    InstrumentationRegistry.getInstrumentation().targetContext,
                    LocalDatabase::class.java,
                )
                .build()
    }

    @After
    fun cleanup() {
        db.close()
    }

    @Test
    fun loadedPagesAndScrollSurviveClockTicksExpiryAndSavedStateRestoration() = runBlocking {
        val base = System.currentTimeMillis()
        db.withTransaction {
            repeat(160) { n ->
                val id = n.toString().padStart(3, '0')
                db.dao()
                    .put(
                        LocalRecord(
                            "question:$id",
                            "question",
                            id,
                            buildJsonObject {
                                    put("prompt", "question-$id")
                                    put("status", "pending")
                                    put("updated_at", 160 - n)
                                    put("created_at", base)
                                    put(
                                        "expires_at",
                                        if (n == 0) JsonPrimitive(base + 120_000) else JsonNull,
                                    )
                                    put("options", JsonArray(emptyList()))
                                }
                                .toString(),
                        )
                    )
            }
        }
        val ticks = MutableStateFlow(base)
        val delivered = AtomicLong()
        val clock = flow {
            ticks.collect {
                emit(it)
                delivered.set(it)
            }
        }
        var generations by mutableIntStateOf(0)
        lateinit var cached: LazyPagingItems<LocalRecord>
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme {
                val model: RecordsViewModel =
                    viewModel(
                        key = "records-question-own",
                        factory =
                            viewModelFactory {
                                initializer {
                                    RecordsViewModel(db.dao(), "question", "own", RecordQuery())
                                }
                            },
                    )
                cached = model.records.collectAsLazyPagingItems()
                LaunchedEffect(model) { model.records.collect { generations++ } }
                RecordsScreen(
                    Destination.QUESTION,
                    db.dao(),
                    "own",
                    emptySet(),
                    emptySet(),
                    null,
                    {},
                    { _, _ -> },
                    {},
                    { _, _, _ -> },
                    clock = clock,
                )
            }
        }
        compose.waitUntil(5000) { delivered.get() == base && cached.itemCount == 160 }
        compose.onNodeWithTag("records-question").performScrollToIndex(100)
        compose.waitUntil(5000) { cached.itemSnapshotList.items.size == 160 }
        compose.onNodeWithTag("records-question").performScrollToIndex(145)
        compose.onNodeWithText("question-143").assertIsDisplayed()
        val originalGenerations = generations
        ticks.value = base + 60_000
        compose.waitUntil(5000) { delivered.get() == base + 60_000 }
        compose.waitForIdle()
        assertEquals(originalGenerations, generations)
        assertEquals(160, cached.itemSnapshotList.items.size)
        compose.onNodeWithText("question-143").assertIsDisplayed()
        ticks.value = base + 120_000
        compose.waitUntil(5000) { delivered.get() == base + 120_000 && cached.itemCount == 159 }
        compose.onNodeWithText("question-143").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("question-143").assertIsDisplayed()
        assertEquals(159, cached.itemCount)
    }
}

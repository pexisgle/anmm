package dev.pexisgle.anmm

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.text.Spanned
import android.widget.TextView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.ui.AnmmTheme
import dev.pexisgle.anmm.ui.MarkdownBody
import io.noties.markwon.core.spans.CodeSpan
import io.noties.markwon.core.spans.LinkSpan
import io.noties.markwon.core.spans.StrongEmphasisSpan
import org.hamcrest.Matchers.containsString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MarkdownBodyTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun commonMarkRendersHeadingsEmphasisCodeAndLists() {
        compose.setContent {
            AnmmTheme {
                MarkdownBody("## Heading\n\n**Important** and `code`\n\n1. First\n2. Second")
            }
        }
        onView(withText(containsString("Heading"))).check { view, error ->
            if (error != null) throw error
            val text = (view as TextView).text as Spanned
            assertFalse(text.toString().contains("##"))
            assertTrue(text.toString().contains("First"))
            assertTrue(text.toString().contains("Second"))
            assertEquals(1, text.getSpans(0, text.length, StrongEmphasisSpan::class.java).size)
            assertEquals(1, text.getSpans(0, text.length, CodeSpan::class.java).size)
        }
    }

    @Test
    fun markdownLinksUseTheApplicationUrlPolicy() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor =
            instrumentation.addMonitor(
                IntentFilter(Intent.ACTION_VIEW),
                Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
                true,
            )
        try {
            compose.setContent { AnmmTheme { MarkdownBody("[unsafe](javascript:alert(1))") } }
            onView(withText("unsafe")).check { view, error ->
                if (error != null) throw error
                val text = (view as TextView).text as Spanned
                val link = text.getSpans(0, text.length, LinkSpan::class.java).single()
                link.onClick(view)
            }
            assertEquals(0, monitor.hits)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }
}

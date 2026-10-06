package dev.pexisgle.anmm.ui

import android.widget.TextView
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import dev.pexisgle.anmm.network.openTaskLink
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.SoftBreakAddsNewLinePlugin

@Composable
fun MarkdownBody(body: String) {
    val context = LocalContext.current
    val markwon =
        remember(context) {
            Markwon.builder(context)
                .usePlugin(SoftBreakAddsNewLinePlugin.create())
                .usePlugin(
                    object : AbstractMarkwonPlugin() {
                        override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                            builder.linkResolver { view, link -> openTaskLink(view.context, link) }
                        }
                    }
                )
                .build()
        }
    val rendered = remember(markwon, body) { markwon.toMarkdown(body) }
    val color = MaterialTheme.colorScheme.onSurface.toArgb()
    val size = MaterialTheme.typography.bodyMedium.fontSize.value
    AndroidView(
        modifier = Modifier.testTag("markdown-body"),
        factory = { TextView(it) },
        update = {
            it.setTextColor(color)
            it.textSize = size
            markwon.setParsedMarkdown(it, rendered)
        },
    )
}

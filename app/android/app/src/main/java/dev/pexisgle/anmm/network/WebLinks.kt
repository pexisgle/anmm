package dev.pexisgle.anmm.network

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent

fun openTaskLink(context: Context, value: String) {
    val url = taskLink(value) ?: return
    try {
        CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(url).normalizeScheme())
    } catch (_: android.content.ActivityNotFoundException) {
        Toast.makeText(context, "リンクを開くブラウザが見つかりません", Toast.LENGTH_SHORT).show()
    }
}

fun taskLinkIntent(value: String): Intent? =
    taskLink(value)?.let {
        Intent(Intent.ACTION_VIEW, Uri.parse(it).normalizeScheme())
            .addCategory(Intent.CATEGORY_BROWSABLE)
    }

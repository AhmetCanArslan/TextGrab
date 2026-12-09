package com.arslan.textgrab

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object UpdateChecker {
    private const val API = "https://api.github.com/repos/ahmetcanarslan/textgrab/releases/latest"
    private const val TIMEOUT_MS = 8000
    const val PREFS = "updates"
    const val KEY_AUTO_CHECK = "auto_check"
    private const val KEY_SKIPPED = "skipped"

    data class Release(val tag: String, val url: String)

    fun isNewer(remote: String, local: String): Boolean {
        val r = parts(remote)
        val l = parts(local)
        val diff = (0 until maxOf(r.size, l.size)).map { r.getOrElse(it) { 0 } - l.getOrElse(it) { 0 } }
        return diff.firstOrNull { it != 0 }?.let { it > 0 } ?: false
    }

    private fun parts(v: String) = v.trim().removePrefix("v").split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }

    fun fetchLatest(): Release {
        val conn = URL(API).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            Release(json.getString("tag_name"), json.getString("html_url"))
        } finally {
            conn.disconnect()
        }
    }

    fun shouldOffer(context: Context, release: Release) =
        release.tag != context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SKIPPED, null) &&
            isNewer(release.tag, BuildConfig.VERSION_NAME)

    fun showDialog(context: Context, release: Release) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.update_available_title)
            .setMessage(context.getString(R.string.update_available_message, release.tag.removePrefix("v")))
            .setPositiveButton(R.string.update_download) { _, _ ->
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.url))) }
            }
            .setNeutralButton(R.string.update_skip_version) { _, _ ->
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_SKIPPED, release.tag).apply()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

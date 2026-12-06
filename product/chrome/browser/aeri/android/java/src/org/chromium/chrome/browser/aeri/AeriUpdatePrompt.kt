// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.chromium.base.version_info.VersionInfo
import org.json.JSONException
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Shows release reminders only while a regular browser window can present them. */
@SuppressLint("UseKtx") // The Chromium target uses the Java AndroidX Core library.
internal class AeriUpdatePrompt(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val isBrowsing: () -> Boolean,
) {
    companion object {
        private val CHECK_INTERVAL = TimeUnit.HOURS.toMillis(24)
        private val RETRY_INTERVAL = TimeUnit.HOURS.toMillis(1)
        private var cachedRelease: AeriUpdates.Release? = null
        private var checking = false

        fun recentlyChecked(timestamp: Long, now: Long, interval: Long): Boolean =
            timestamp > 0 && timestamp <= now && now - timestamp < interval
    }

    private val installed by lazy { AeriUpdates.installedVersion(activity) }
    private val preferences by lazy { activity.getSharedPreferences("aeri_updates", Context.MODE_PRIVATE) }
    private var scheduled: Job? = null
    private var sheet: AeriModalSheet? = null

    fun schedule() {
        val version = installed ?: return
        if (!canPresent() || scheduled?.isActive == true || checking) return
        val now = System.currentTimeMillis()
        val lastCheck = preferences.getLong("last_check", 0)
        val interval = if (preferences.getBoolean("check_succeeded", false)) CHECK_INTERVAL else RETRY_INTERVAL
        val needsCheck = !recentlyChecked(lastCheck, now, interval)
        if (!needsCheck && !shouldShow(cachedRelease, version, now)) return
        scheduled = scope.launch {
            // Let startup, restored tabs and window transition animations finish.
            delay(1800)
            if (!canPresent() || checking) return@launch
            if (needsCheck && preferences.getLong("last_check", 0) == lastCheck) refresh()
            val release = cachedRelease ?: return@launch
            if (canPresent() && shouldShow(release, version, System.currentTimeMillis())) show(release)
        }
    }

    fun destroy() {
        scheduled?.cancel()
        sheet?.dismiss(animate = false)
    }

    private fun canPresent(): Boolean {
        if (sheet != null || activity.isFinishing || activity.isDestroyed ||
            !activity.hasWindowFocus() || !isBrowsing()) return false
        val decor = activity.window.decorView
        return decor.windowVisibility == View.VISIBLE &&
            ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) != true
    }

    private fun shouldShow(release: AeriUpdates.Release?, installed: String, now: Long): Boolean {
        if (release == null || !AeriUpdates.shouldPrompt(release, installed, VersionInfo.getProductVersion())) {
            return false
        }
        return preferences.getString("reminded_version", null) != release.version ||
            !recentlyChecked(preferences.getLong("last_reminder", 0), now, CHECK_INTERVAL)
    }

    private suspend fun refresh() {
        checking = true
        cachedRelease = null
        preferences.edit().putLong("last_check", System.currentTimeMillis())
            .putBoolean("check_succeeded", false).apply()
        try {
            cachedRelease = AeriUpdates.latest()
            preferences.edit().putBoolean("check_succeeded", true).apply()
        } catch (_: IOException) {
            // Foreground checks retry quietly on a later visit. About shows manual errors.
        } catch (_: JSONException) {
            // Incomplete or invalid release metadata must never prompt for a download.
        } finally {
            checking = false
        }
    }

    private fun show(release: AeriUpdates.Release) {
        val title = R.string.aeri_update_important
        val prompt = AeriModalSheet(activity, title) { sheet = null }
        val dp = { value: Int -> AeriUi.dp(activity, value) }
        prompt.body.setPaddingRelative(dp(AeriUi.MARGIN), dp(20), dp(AeriUi.MARGIN), dp(AeriUi.GAP))
        prompt.body.addView(AeriUi.text(activity, 23f).apply {
            setText(title)
            isAccessibilityHeading = true
        })
        val engine = VersionInfo.getProductVersion()
        val description = if (with(AeriUpdates) { release.hasNewerEngine(engine) }) {
            activity.getString(R.string.aeri_update_engine_available, release.version, release.engine)
        } else {
            activity.getString(R.string.aeri_update_available, release.version)
        }
        prompt.body.addView(AeriUi.text(activity, 16f, AeriUi.MUTED).apply {
            text = description
            setPadding(0, dp(9), 0, dp(12))
        })
        val status = AeriUi.text(activity, 14f, AeriUi.MUTED).apply {
            text = android.text.format.Formatter.formatShortFileSize(activity, release.size)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, 0, 0, dp(12))
        }
        prompt.body.addView(status)

        fun button(label: Int, primary: Boolean) = AeriUi.text(
            activity, 15f, if (primary) AeriUi.onAccent(activity) else AeriUi.color(activity, AeriUi.TEXT),
        ).apply {
            setText(label)
            gravity = Gravity.CENTER
            isFocusable = true
            minHeight = dp(AeriUi.TARGET)
            setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
            background = AeriUi.ripple(activity,
                if (primary) AeriUi.accent(activity) else AeriUi.color(activity, AeriUi.GROUP), 24)
        }
        val download = button(R.string.aeri_update_download, primary = true)
        val later = button(R.string.aeri_update_later, primary = false)
        later.setOnClickWithHaptic { prompt.dismiss() }
        download.setOnClickWithHaptic {
            download.isEnabled = false
            scope.launch {
                val started = AeriUpdates.download(activity.applicationContext, release)
                if (sheet !== prompt) return@launch
                status.setText(if (started) R.string.aeri_update_queued else R.string.aeri_update_failed)
                if (started) {
                    download.visibility = View.GONE
                    later.setText(android.R.string.ok)
                } else download.isEnabled = true
            }
        }
        prompt.body.addView(LinearLayout(activity).apply {
            addView(later, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(download, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.6f).apply {
                marginStart = dp(8)
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheet = prompt
        if (prompt.show()) {
            preferences.edit().putString("reminded_version", release.version)
                .putLong("last_reminder", System.currentTimeMillis()).apply()
        } else sheet = null
    }
}

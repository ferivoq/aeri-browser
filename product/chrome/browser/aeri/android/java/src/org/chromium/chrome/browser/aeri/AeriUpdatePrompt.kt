// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.view.View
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
    private val downloads by lazy { AeriUpdateDownload(activity.applicationContext) }
    private var checkedTransfer = false
    private var sheet: AeriUpdateSheet? = null

    fun schedule() {
        val version = installed ?: return
        if (!canPresent() || scheduled?.isActive == true || checking) return
        val now = System.currentTimeMillis()
        val lastCheck = preferences.getLong("last_check", 0)
        val interval = if (preferences.getBoolean("check_succeeded", false)) CHECK_INTERVAL else RETRY_INTERVAL
        val needsCheck = !recentlyChecked(lastCheck, now, interval)
        if (checkedTransfer && !needsCheck && !shouldShow(cachedRelease, version, now)) return
        scheduled = scope.launch {
            // Let startup, restored tabs and window transition animations finish.
            delay(1800)
            if (!canPresent() || checking) return@launch
            val pending = try {
                downloads.pending()
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            }
            checkedTransfer = true
            if (needsCheck && preferences.getLong("last_check", 0) == lastCheck) refresh()
            val release = cachedRelease ?: return@launch
            if (canPresent() && shouldShow(release, version, System.currentTimeMillis()) &&
                show(release, pending?.takeIf { it.version == release.version }, important = true)) {
                preferences.edit().putString("reminded_version", release.version)
                    .putLong("last_reminder", System.currentTimeMillis()).apply()
            }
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

    fun show(release: AeriUpdates.Release?, pending: AeriUpdateDownload.Pending?, important: Boolean = false): Boolean {
        if (sheet != null || activity.isFinishing || activity.isDestroyed) return false
        val version = release?.version ?: requireNotNull(pending).version
        val engine = VersionInfo.getProductVersion()
        val description = if (release != null && with(AeriUpdates) { release.hasNewerEngine(engine) }) {
            activity.getString(R.string.aeri_update_engine_available, version, release.engine)
        } else {
            activity.getString(R.string.aeri_update_available, version)
        }
        val title = if (important) R.string.aeri_update_important else R.string.aeri_update_title
        val installer = AeriUpdateSheet(activity, scope, release, pending, title, description) { sheet = null }
        sheet = installer
        if (installer.show()) return true
        sheet = null
        return false
    }
}

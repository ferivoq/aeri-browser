// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

/** Shared update controls for the startup reminder and Settings → About. */
internal class AeriUpdateSheet(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val release: AeriUpdates.Release?,
    pending: AeriUpdateDownload.Pending?,
    @StringRes title: Int,
    description: String,
    onClose: () -> Unit,
) {
    private val downloads = AeriUpdateDownload(activity.applicationContext)
    private var transfer = pending
    private var work: Job? = null
    private var returningFromPermission = false
    private val modal = AeriModalSheet(activity, title) {
        work?.cancel()
        onClose()
    }
    private val status = AeriUi.text(activity, 14f, AeriUi.MUTED).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, 0, 0, dp(12))
        text = Formatter.formatShortFileSize(activity, release?.size ?: requireNotNull(pending).size)
    }
    private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        progressTintList = ColorStateList.valueOf(AeriUi.accent(activity))
        indeterminateTintList = progressTintList
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }
    private val secondary = button(R.string.aeri_update_later, primary = false)
    private val update = button(R.string.aeri_update_action, primary = true)

    init {
        modal.body.setPaddingRelative(dp(AeriUi.MARGIN), dp(20), dp(AeriUi.MARGIN), dp(AeriUi.GAP))
        modal.body.addView(AeriUi.text(activity, 23f).apply { setText(title); isAccessibilityHeading = true })
        modal.body.addView(AeriUi.text(activity, 16f, AeriUi.MUTED).apply {
            text = description
            setPadding(0, dp(9), 0, dp(12))
        })
        modal.body.addView(status)
        modal.body.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(5)).apply {
            bottomMargin = dp(12)
        })
        modal.body.addView(LinearLayout(activity).apply {
            addView(secondary, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(update, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.4f).apply { marginStart = dp(8) })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        secondary.setOnClickWithHaptic { modal.dismiss() }
        update.setOnClickWithHaptic { runUpdate() }
        modal.body.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            if (focused && returningFromPermission) {
                returningFromPermission = false
                ready()
            }
        }
    }

    fun show(): Boolean {
        if (!modal.show()) return false
        transfer?.let { runUpdate(resume = true) }
        return true
    }

    fun dismiss(animate: Boolean = true) = modal.dismiss(animate)

    private fun runUpdate(resume: Boolean = false) {
        if (work?.isActive == true) return
        update.isEnabled = false
        work = scope.launch {
            try {
                val pending = transfer ?: downloads.start(requireNotNull(release)).also { transfer = it }
                var watchedDownload = false
                while (true) {
                    when (val state = downloads.status(pending)) {
                        is AeriUpdateDownload.Status.Downloading -> {
                            watchedDownload = true
                            progress.visibility = View.VISIBLE
                            progress.isIndeterminate = state.waiting
                            val percent = (100 * state.bytes / pending.size).toInt()
                            progress.progress = percent
                            val detail = if (state.waiting) activity.getString(R.string.aeri_update_waiting) else
                                activity.getString(R.string.aeri_update_progress, percent)
                            if (status.text != detail) status.text = detail
                            secondary.setText(android.R.string.cancel)
                            secondary.setOnClickWithHaptic { cancel(pending) }
                        }
                        AeriUpdateDownload.Status.Complete -> {
                            ready()
                            if (resume || !modal.body.hasWindowFocus()) return@launch
                            // Automatic handoff follows a user-initiated download. An existing
                            // completed transfer always requires tapping Install after reopening.
                            if (!watchedDownload || activity.packageManager.canRequestPackageInstalls()) install(pending)
                            return@launch
                        }
                        AeriUpdateDownload.Status.Failed -> {
                            downloads.cancel(pending)
                            transfer = null
                            failed(R.string.aeri_update_failed)
                            return@launch
                        }
                    }
                    delay(500)
                }
            } catch (_: AeriUpdateDownload.InvalidPackage) {
                transfer?.let { downloads.cancel(it) }
                transfer = null
                failed(R.string.aeri_update_verification_failed)
            } catch (_: IOException) {
                failed(R.string.aeri_update_failed)
            } catch (_: SecurityException) {
                failed(R.string.aeri_update_install_failed)
            } catch (_: IllegalArgumentException) {
                failed(R.string.aeri_update_install_failed)
            } catch (_: IllegalStateException) {
                failed(R.string.aeri_update_failed)
            }
        }
    }

    private suspend fun install(pending: AeriUpdateDownload.Pending) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            returningFromPermission = launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.fromParts("package", activity.packageName, null)))
            return
        }
        status.setText(R.string.aeri_update_verifying)
        update.isEnabled = false
        val intent = downloads.verifiedInstallIntent(pending)
        if (!modal.body.hasWindowFocus() || launch(intent)) ready()
    }

    private fun launch(intent: Intent): Boolean =
        try {
            activity.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            failed(R.string.aeri_update_install_failed)
            false
        }

    private fun cancel(pending: AeriUpdateDownload.Pending) {
        work?.cancel()
        secondary.isEnabled = false
        work = scope.launch {
            try {
                downloads.cancel(pending)
                modal.dismiss()
            } catch (_: RuntimeException) {
                failed(R.string.aeri_update_failed)
            } catch (_: IOException) {
                failed(R.string.aeri_update_failed)
            }
        }
    }

    private fun ready() {
        val allowed = activity.packageManager.canRequestPackageInstalls()
        control(if (allowed) R.string.aeri_update_ready else R.string.aeri_update_permission,
            if (allowed) R.string.aeri_update_install else R.string.aeri_update_allow)
    }

    private fun failed(@StringRes detail: Int) {
        control(detail, R.string.aeri_update_retry)
        if (release == null && transfer == null) update.visibility = View.GONE
    }

    private fun control(@StringRes detail: Int, @StringRes action: Int) {
        status.setText(detail)
        progress.visibility = View.GONE
        secondary.isEnabled = true
        secondary.setText(R.string.aeri_update_later)
        secondary.setOnClickWithHaptic { modal.dismiss() }
        update.isEnabled = true
        update.setText(action)
    }

    private fun button(@StringRes label: Int, primary: Boolean) = AeriUi.text(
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

    private fun dp(value: Int) = AeriUi.dp(activity, value)
}

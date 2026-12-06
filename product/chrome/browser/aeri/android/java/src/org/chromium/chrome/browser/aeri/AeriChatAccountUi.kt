// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.core.net.toUri
import org.chromium.base.ActivityState
import org.chromium.base.ApplicationStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Account management stays in the Settings activity. Only the authorization URL leaves Aeri. */
internal class AeriChatAccountUi(private val activity: Activity, private val scope: CoroutineScope) {
    private var sheet: AeriModalSheet? = null
    private var work: Job? = null

    fun manage(signedIn: Boolean, refresh: () -> Unit) {
        if (sheet != null || activity.isFinishing || activity.isDestroyed) return
        lateinit var dialog: AeriModalSheet
        dialog = AeriModalSheet(activity, R.string.aeri_chat_account, fitBelowStatusBar = true) {
            if (sheet === dialog) {
                work?.cancel()
                work = null
                sheet = null
            }
        }
        sheet = dialog
        dialog.body.setPaddingRelative(dp(18), dp(18), dp(18), dp(12))
        if (!dialog.show()) {
            sheet = null
            return
        }
        showAccounts(dialog, signedIn, refresh)
    }

    private fun showAccounts(dialog: AeriModalSheet, signedIn: Boolean, refresh: () -> Unit) {
        run(dialog, R.string.aeri_loading) {
            val accounts = AeriChatAuth.accounts(activity)
            if (!signedIn && accounts.isEmpty()) {
                authorize(dialog, null, refresh)
                return@run
            }
            val active = AeriChatAuth.activeLabel(activity)
            title(dialog)
            if (active != null) {
                detail(dialog, activity.getString(R.string.aeri_chat_active_account, active))
                accounts.firstOrNull { it.label == active }?.let { account ->
                    button(dialog, activity.getString(R.string.aeri_chat_reconnect)) {
                        authorize(dialog, account.id, refresh)
                    }
                }
            }
            val available = accounts.filter { it.label != active }
            if (available.isNotEmpty()) detail(dialog, activity.getString(R.string.aeri_chat_saved_accounts))
            available.forEach { account ->
                button(dialog, account.label) { authorize(dialog, account.id, refresh) }
            }
            button(dialog, activity.getString(R.string.aeri_chat_add_account)) { authorize(dialog, null, refresh) }
            if (active != null) {
                button(dialog, activity.getString(R.string.aeri_ai_chatgpt_sign_out)) {
                    run(dialog, R.string.aeri_chat_disconnecting) {
                        try {
                            AeriChatAuth.signOut(activity)
                        } finally {
                            // Local credentials are invalidated even if remote revocation fails or
                            // the sheet closes while revocation is in flight.
                            if (!activity.isDestroyed && !activity.isFinishing) refresh()
                        }
                        dialog.dismiss()
                    }
                }
            }
        }
    }

    private fun authorize(dialog: AeriModalSheet, account: String?, refresh: () -> Unit) {
        run(dialog, R.string.aeri_chat_wait_for_browser) {
            try {
                AeriChatAuth.signIn(activity, account, beforeExchange = ::awaitForeground, openUrl = ::openBrowser)
            } finally {
                if (!activity.isDestroyed && !activity.isFinishing) refresh()
            }
            dialog.dismiss()
        }
    }

    /** Android may restrict background network access while the external browser owns the screen. */
    private suspend fun awaitForeground() {
        when (ApplicationStatus.getStateForActivity(activity)) {
            ActivityState.RESUMED -> return
            ActivityState.DESTROYED -> throw CancellationException()
        }
        val resumed = CompletableDeferred<Unit>()
        val listener = ApplicationStatus.ActivityStateListener { _, state ->
            when (state) {
                ActivityState.RESUMED -> resumed.complete(Unit)
                ActivityState.DESTROYED -> resumed.cancel()
            }
        }
        ApplicationStatus.registerStateListenerForActivity(listener, activity)
        try {
            if (withTimeoutOrNull(120_000L) { resumed.await() } == null) {
                throw AeriChatAuth.Failure(AeriChatAuth.Reason.TIMEOUT)
            }
        } finally {
            ApplicationStatus.unregisterActivityStateListener(listener)
        }
    }

    private fun run(dialog: AeriModalSheet, progress: Int, action: suspend () -> Unit) {
        title(dialog)
        detail(dialog, activity.getString(progress))
        button(dialog, activity.getString(R.string.aeri_cancel)) { dialog.dismiss(animate = false) }
        work = scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (sheet !== dialog) return@launch
                title(dialog)
                detail(dialog, activity.getString(errorMessage(e)))
                (e as? AeriChatAuth.Failure)?.diagnostic?.let { code ->
                    detail(dialog, activity.getString(R.string.aeri_chat_connection_details, code))
                    android.util.Log.w("AeriChatAuth", code)
                }
                button(dialog, activity.getString(android.R.string.ok)) { dialog.dismiss() }
            }
        }
    }

    // Restrict selection to exported activities that Android identifies as general web browsers.
    // Resolving a generic URL avoids domain-specific app link handlers. Explicit components keep
    // auth out of Aeri even when it holds Android's default browser role.
    private fun openBrowser(authorization: String) {
        val uri = authorization.toUri()
        require(uri.scheme == "https" && uri.encodedAuthority == "auth.openai.com" &&
            uri.path == "/api/accounts/authorize")
        val probe = Intent(Intent.ACTION_VIEW, "https://example.org/".toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        val pm = activity.packageManager
        // Without MATCH_ALL Android can return just the current default browser, including Aeri.
        val flags = PackageManager.MATCH_ALL or PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER
        val candidates = pm.queryIntentActivities(probe, flags).mapNotNull { result ->
            val info = result.activityInfo
            val filter = result.filter ?: return@mapNotNull null
            if (filter.countDataAuthorities() != 0 || !info.exported || info.packageName == activity.packageName) null
            else ComponentName(info.packageName, info.name)
        }.distinctBy { it.packageName }
        if (candidates.isEmpty()) throw ActivityNotFoundException()
        val preferred = pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        val intents = candidates.map { Intent(probe).setData(uri).setComponent(it) }
        val target = intents.firstOrNull { it.component?.packageName == preferred } ?: intents.singleOrNull()
        val launch = target ?: Intent.createChooser(intents.first(), activity.getString(R.string.aeri_chat_browser_picker))
            .putExtra(Intent.EXTRA_INITIAL_INTENTS, intents.drop(1).toTypedArray())
        activity.startActivity(launch)
    }

    private fun errorMessage(e: Exception): Int = when (e) {
        is ActivityNotFoundException, is SecurityException -> R.string.aeri_chat_no_browser
        is AeriChatAuth.Failure -> authErrorMessage(e)
        else -> R.string.aeri_chat_unverified_sign_in
    }

    private fun authErrorMessage(e: AeriChatAuth.Failure): Int {
        if (e.kind == AeriChatAuth.Kind.INVALID_GRANT) return R.string.aeri_chat_session_expired
        if (e.status == 429) return R.string.aeri_chat_sign_in_limited
        if (e.status in 500..599) return R.string.aeri_chat_sign_in_unavailable
        if (e.reason == AeriChatAuth.Reason.NETWORK && e.stage in
            setOf(AeriChatAuth.Stage.CALLBACK, AeriChatAuth.Stage.LOOPBACK)) {
            return R.string.aeri_chat_local_connection
        }
        return when (e.reason) {
            AeriChatAuth.Reason.DENIED -> R.string.aeri_chat_plan_consent
            AeriChatAuth.Reason.SIGN_IN_REQUIRED -> R.string.aeri_chat_session_expired
            AeriChatAuth.Reason.TIMEOUT -> R.string.aeri_chat_sign_in_timeout
            AeriChatAuth.Reason.NETWORK -> R.string.aeri_chat_sign_in_network
            AeriChatAuth.Reason.STORAGE -> R.string.aeri_chat_account_storage
            AeriChatAuth.Reason.BUSY -> R.string.aeri_chat_sign_in_busy
            AeriChatAuth.Reason.REVOCATION -> R.string.aeri_chat_remote_disconnect
            AeriChatAuth.Reason.INVALID_RESPONSE -> R.string.aeri_chat_unverified_sign_in
        }
    }

    private fun title(dialog: AeriModalSheet) {
        dialog.body.removeAllViews()
        dialog.body.addView(AeriUi.text(activity, 20f).apply {
            setText(R.string.aeri_chat_account)
            setTypeface(typeface, Typeface.BOLD)
            isAccessibilityHeading = true
        })
    }

    private fun detail(dialog: AeriModalSheet, value: String) {
        dialog.body.addView(AeriUi.text(activity, 15f, AeriUi.MUTED).apply {
            text = value
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, params(10))
    }

    private fun button(dialog: AeriModalSheet, value: String, click: () -> Unit) {
        dialog.body.addView(AeriUi.text(activity, 15f).apply {
            text = value
            gravity = Gravity.CENTER
            setPaddingRelative(dp(14), dp(8), dp(14), dp(8))
            minHeight = dp(AeriUi.TARGET)
            setTextColor(AeriUi.onPill(activity))
            background = AeriUi.ripple(activity, AeriUi.PILL, 22)
            isFocusable = true
            setOnClickWithHaptic { click() }
        }, params(8))
    }

    fun dismiss() {
        val current = sheet
        sheet = null
        work?.cancel()
        work = null
        current?.dismiss(animate = false)
    }

    private fun params(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun dp(value: Int) = AeriUi.dp(activity, value)
}

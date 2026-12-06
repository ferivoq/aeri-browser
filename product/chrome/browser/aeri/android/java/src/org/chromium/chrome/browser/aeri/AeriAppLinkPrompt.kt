// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.verify.domain.DomainVerificationManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import org.chromium.base.Callback
import org.chromium.base.PackageManagerUtils
import org.chromium.chrome.browser.tab.Tab
import org.chromium.chrome.browser.tab.TabObserver
import org.chromium.content_public.browser.NavigationHandle
import org.chromium.url.GURL

/** Asks before handing a web link to an installed app. */
object AeriAppLinkPrompt {
    private data class App(val component: ComponentName, val label: CharSequence)

    internal fun showForAddress(
        activity: Activity,
        tab: Tab?,
        address: String,
        openBrowser: Runnable,
    ): Boolean {
        // Use HTTPS for a host entered without a scheme. Leave searches and explicit
        // non-web schemes to the regular omnibox path.
        if (address.any(Char::isWhitespace)) return false
        val hasWebScheme = address.startsWith("https://", ignoreCase = true) ||
            address.startsWith("http://", ignoreCase = true)
        val url = GURL(if (hasWebScheme) address else "https://$address")
        if (!url.isValid || (url.scheme != "https" && url.scheme != "http") ||
            '.' !in url.host || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            AeriSitePolicy.keepsLinks(activity, url, false)
        ) return false

        val uri = Uri.parse(url.spec)
        val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        val handlers = PackageManagerUtils.queryIntentActivities(
            intent, PackageManager.GET_RESOLVED_FILTER,
        ).filter { result ->
            val filter = result.filter ?: return@filter false
            // Android already checked the URL, including path restrictions. Require a
            // specific host registration so generic browsers don't appear in this sheet.
            filter.hasCategory(Intent.CATEGORY_DEFAULT) && (0 until filter.countDataAuthorities()).any { index ->
                val authority = filter.getDataAuthority(index)
                authority.host != "*" && authority.match(uri) >= 0
            }
        }
        if (handlers.isEmpty()) return false
        return show(activity, tab, url, handlers, Callback { component ->
            try {
                activity.startActivity(Intent(intent).setComponent(component))
            } catch (_: ActivityNotFoundException) {
                openBrowser.run()
            } catch (_: SecurityException) {
                openBrowser.run()
            }
        }, openBrowser, Runnable {})
    }

    @JvmStatic
    fun show(
        activity: Activity,
        tab: Tab?,
        url: GURL,
        handlers: List<ResolveInfo>,
        openApp: Callback<ComponentName>,
        openBrowser: Runnable,
        cancel: Runnable,
    ): Boolean {
        fun isCurrent() = !activity.isDestroyed && !activity.isFinishing &&
            (tab == null || (!tab.isDestroyed && tab.isUserInteractable))
        if (!isCurrent()) return false
        val apps = handlers.mapNotNull { handler ->
            val target = handler.activityInfo ?: return@mapNotNull null
            // The package manager excluded disabled components when resolving the link.
            // ActivityInfo.enabled can still be the manifest value for an enabled alias.
            if (target.packageName == activity.packageName || !target.exported ||
                !linkHandlingAllowed(activity, target.packageName)
            ) return@mapNotNull null
            App(ComponentName(target.packageName, target.name),
                target.applicationInfo.loadLabel(activity.packageManager))
        }.distinctBy { it.component.packageName }.sortedBy { it.label.toString() }
        if (apps.isEmpty()) return false

        var destination = cancel
        lateinit var observer: TabObserver
        val sheet = AeriModalSheet(activity, R.string.aeri_app_link_title, fitBelowStatusBar = true) {
            tab?.removeObserver(observer)
            if (isCurrent()) destination.run() else cancel.run()
        }
        fun select(action: Runnable) {
            destination = action
            sheet.dismiss()
        }
        observer = object : TabObserver {
            private fun close() {
                destination = cancel
                sheet.dismiss(animate = false)
            }

            override fun onHidden(tab: Tab, type: Int) = close()
            override fun onDestroyed(tab: Tab) = close()
            override fun onDidStartNavigationInPrimaryMainFrame(tab: Tab, navigationHandle: NavigationHandle) = close()
        }

        fun dp(value: Int) = AeriUi.dp(activity, value)
        sheet.body.setPaddingRelative(dp(18), dp(16), dp(18), dp(14))
        sheet.body.addView(AeriUi.text(activity, 20f).apply {
            setText(R.string.aeri_app_link_title)
            setTypeface(typeface, Typeface.BOLD)
            isAccessibilityHeading = true
        })
        sheet.body.addView(AeriUi.text(activity, 14f, AeriUi.MUTED).apply {
            text = url.host
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        apps.forEach { app ->
            sheet.body.addView(AeriUi.text(activity, 15f).apply {
                text = activity.getString(R.string.aeri_app_link_open, app.label)
                gravity = Gravity.CENTER
                setPaddingRelative(dp(14), dp(6), dp(14), dp(6))
                minHeight = dp(AeriUi.TARGET)
                setTextColor(AeriUi.onPill(activity))
                background = AeriUi.ripple(activity, AeriUi.PILL, 22)
                isFocusable = true
                setOnClickWithHaptic { select { openApp.onResult(app.component) } }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        sheet.body.addView(AeriUi.text(activity, 15f).apply {
            setText(R.string.aeri_app_link_stay)
            gravity = Gravity.CENTER
            minHeight = dp(AeriUi.TARGET)
            background = AeriUi.ripple(activity, Color.TRANSPARENT, 22)
            isFocusable = true
            setOnClickWithHaptic { select(openBrowser) }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })

        if (!sheet.show()) return false
        tab?.addObserver(observer)
        return true
    }

    private fun linkHandlingAllowed(activity: Activity, packageName: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val manager = activity.getSystemService(DomainVerificationManager::class.java) ?: return true
        return runCatching { manager.getDomainVerificationUserState(packageName)?.isLinkHandlingAllowed }
            .getOrNull() != false
    }
}

// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import org.chromium.chrome.browser.ui.native_page.BasicNativePage
import org.chromium.chrome.browser.ui.native_page.NativePageHost
import org.chromium.components.embedder_support.util.UrlUtilities
import org.chromium.components.url_formatter.UrlFormatter
import org.chromium.url.GURL

/** Routes the browser's own addresses without opening Chromium's user-facing pages. */
object AeriInternalPages {
    enum class Destination(val title: Int) {
        DOWNLOADS(R.string.aeri_downloads),
        HISTORY(R.string.aeri_history),
        PINS(R.string.aeri_bookmarks),
        SETTINGS(R.string.aeri_settings),
        NEW_TAB(R.string.aeri_new_tab),
        UNAVAILABLE(R.string.aeri_internal_page_unavailable),
    }

    internal fun forAddress(address: String): Destination? {
        val input = address.trim()
        val url = GURL(input)
        if (destination(url) == null) return null
        return destination(UrlFormatter.fixupUrl(input)) ?: Destination.UNAVAILABLE
    }

    @JvmStatic
    fun destination(url: GURL): Destination? {
        val scheme = url.scheme
        if (scheme == "view-source") {
            val source = url.path
            return if (isBrowserScheme(source.substringBefore(':').lowercase())) {
                Destination.UNAVAILABLE
            } else null
        }
        if (!isBrowserScheme(scheme)) return null
        if (scheme == "about") {
            return when (url.path) {
                "blank", "srcdoc" -> null
                "newtab" -> Destination.NEW_TAB
                else -> Destination.UNAVAILABLE
            }
        }
        if (scheme != "chrome" && scheme != "chrome-native") return Destination.UNAVAILABLE
        if (UrlUtilities.isNtpUrl(url)) return Destination.NEW_TAB
        return when (url.host) {
            "downloads" -> Destination.DOWNLOADS
            "history" -> Destination.HISTORY
            "bookmarks" -> Destination.PINS
            "settings" -> Destination.SETTINGS
            // This read-only document contains the licenses bundled with the APK.
            "credits" -> if (scheme == "chrome" && url.path == "/") null else Destination.UNAVAILABLE
            "aeri-ai", "pdf" -> if (scheme == "chrome-native") null else Destination.UNAVAILABLE
            else -> Destination.UNAVAILABLE
        }
    }

    private fun isBrowserScheme(scheme: String) = when (scheme) {
        "about", "chrome", "chrome-native", "chrome-untrusted", "chrome-search",
        "chrome-error", "chrome-devtools", "devtools" -> true
        else -> false
    }

    /** Native content is installed before the shell or its overlays can reveal the tab. */
    class Page(
        host: NativePageHost,
        private val address: GURL,
        private val destination: Destination,
        incognito: Boolean,
        open: Runnable,
    ) : BasicNativePage(host) {
        private val context = host.context
        private val newTab = destination == Destination.NEW_TAB
        private val surface = AeriUi.color(context,
            if (newTab && incognito) AeriUi.PRIVATE_SURFACE else AeriUi.SURFACE)

        init {
            val content = if (newTab) View(context).apply {
                // Chromium can restore or create an internal placeholder before the shell is ready.
                // Keep this backing view inert while Aeri selects a page or shows the tab overview.
                if (incognito) setBackgroundColor(surface) else background = AeriUi.backdrop(context)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            } else LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                val padding = AeriUi.dp(context, 24)
                setPadding(padding, padding, padding, padding)
                setBackgroundColor(surface)
                addView(AeriUi.text(context, 24f).apply {
                    gravity = Gravity.CENTER
                    setText(destination.title)
                })
                addView(AeriUi.text(context, 15f).apply {
                    gravity = Gravity.CENTER
                    setText(if (destination == Destination.UNAVAILABLE)
                        R.string.aeri_internal_page_unavailable_detail else R.string.aeri_open_internal_page)
                    minHeight = AeriUi.dp(context, 48)
                    if (destination != Destination.UNAVAILABLE) {
                        background = AeriUi.ripple(context, AeriUi.GROUP, 24)
                        setPaddingRelative(padding, 0, padding, 0)
                        isFocusable = true
                        setOnClickWithHaptic { open.run() }
                    }
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = AeriUi.dp(context, 12) })
            }
            initWithView(content)
            updateForUrl(address.spec)
        }

        override fun getTitle() = context.getString(destination.title)
        override fun getHost() = address.host
        override fun getBackgroundColor() = surface
        override fun needsToolbarShadow() = false
    }

}

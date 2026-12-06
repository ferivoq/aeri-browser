// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.widget.LinearLayout
import android.widget.Switch
import androidx.activity.ComponentDialog
import org.chromium.chrome.browser.tab.Tab
import org.chromium.components.embedder_support.util.UrlUtilities
import org.chromium.content_public.browser.LoadUrlParams
import org.chromium.ui.base.PageTransition

/** Open Google's website translation proxy after the user approves sending the page URL. */
internal class AeriTranslate(
    private val activity: Activity,
    private val activeTab: () -> Tab?,
) {
    private val preferences = AeriPreferences(activity)
    private var confirmation: ComponentDialog? = null

    fun canTranslate(tab: Tab): Boolean {
        val url = tab.url
        return !tab.isDestroyed && !tab.isNativePage && UrlUtilities.isHttpOrHttps(url) &&
            url.username.isEmpty() && url.password.isEmpty() &&
            url.host.trimEnd('.').let { it != "translate.goog" && !it.endsWith(".translate.goog") }
    }

    fun show(tab: Tab) {
        if (confirmation != null || activity.isFinishing || activity.isDestroyed ||
            tab !== activeTab() || !canTranslate(tab)
        ) return

        val source = tab.url
        fun open(remember: Boolean) {
            if (tab !== activeTab() || tab.isDestroyed || tab.url != source) return
            if (remember) preferences.skipTranslateDisclosure = true
            val page = Uri.parse(source.spec).buildUpon().fragment(null).build()
            val locale = activity.resources.configuration.locales[0]
            val language = when (locale.language) {
                "zh" -> if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) "zh-TW" else "zh-CN"
                "", "und" -> "en"
                else -> locale.language
            }
            // Google encodes the source host and redirects to its corresponding translate.goog URL.
            val target = Uri.Builder().scheme("https").authority("translate.google.com").path("translate")
                .appendQueryParameter("sl", "auto")
                .appendQueryParameter("tl", language)
                .appendQueryParameter("u", page.toString())
                .build()
            tab.loadUrl(LoadUrlParams(target.toString(), PageTransition.LINK))
        }
        if (preferences.skipTranslateDisclosure) {
            open(remember = false)
            return
        }

        val dialog = ComponentDialog(activity, android.R.style.Theme_Material_Dialog_Alert)
        confirmation = dialog
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(AeriUi.surface(activity, Color.TRANSPARENT, 0))
        dialog.setOnDismissListener { if (confirmation === dialog) confirmation = null }
        val remember = Switch(activity).apply {
            setText(R.string.aeri_translate_skip_disclosure)
            textSize = 15f
            setTextColor(AeriUi.color(activity, AeriUi.TEXT))
            minHeight = dp(AeriUi.TARGET)
            AeriUi.styleSwitch(activity, this)
        }
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = AeriUi.surface(activity, AeriUi.SURFACE, 28)
            setPaddingRelative(dp(20), dp(20), dp(20), dp(12))
            addView(AeriUi.text(activity, 19f).apply {
                setText(R.string.aeri_translate_with_google)
                setTypeface(typeface, Typeface.BOLD)
                isAccessibilityHeading = true
            })
            addView(AeriUi.text(activity, 15f, AeriUi.MUTED).apply {
                setText(R.string.aeri_translate_disclosure)
                setPadding(0, dp(10), 0, dp(12))
            })
            addView(remember, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(LinearLayout(activity).apply {
                gravity = Gravity.END
                addView(action(R.string.aeri_cancel, Color.TRANSPARENT) { dialog.dismiss() })
                addView(action(R.string.aeri_translate, AeriUi.PILL) {
                    dialog.dismiss()
                    open(remember.isChecked)
                })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }
        dialog.setContentView(panel)
        dialog.show()
        val width = minOf(dp(420), (activity.window.decorView.width - dp(36)).coerceAtLeast(dp(250)))
        dialog.window?.setLayout(width, WRAP_CONTENT)
    }

    fun dismiss() = confirmation?.dismiss()

    private fun action(label: Int, color: Int, click: () -> Unit) = AeriUi.text(activity, 15f).apply {
        setText(label)
        if (color == AeriUi.PILL) setTextColor(AeriUi.onPill(activity))
        minHeight = dp(AeriUi.TARGET)
        gravity = Gravity.CENTER
        setPaddingRelative(dp(16), 0, dp(16), 0)
        background = AeriUi.ripple(activity, color, 24)
        isFocusable = true
        setOnClickWithHaptic { click() }
    }

    private fun dp(value: Int) = AeriUi.dp(activity, value)
}

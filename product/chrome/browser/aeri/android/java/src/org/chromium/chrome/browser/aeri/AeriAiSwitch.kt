// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ImageButton
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Keeps the result mode control available above the bottom bar on both pages. */
internal class AeriAiSwitch(
    activity: Activity,
    private val bar: () -> View,
    onSelect: (web: Boolean) -> Unit,
) {
    private val context = activity
    private val stage = activity.window.decorView as ViewGroup
    private val ai by lazy { AeriUi.button(context, AeriUi.Icon.SPARKLE, R.string.aeri_ai_answer) { onSelect(false) } }
    private val web by lazy { AeriUi.button(context, AeriUi.Icon.GLOBE, R.string.aeri_ai_web_results) { onSelect(true) } }
    private val selection by lazy { View(context).apply {
        background = AeriUi.surface(context, AeriUi.PILL, 22)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    } }
    private val viewDelegate = lazy { FrameLayout(context).apply {
        background = AeriUi.surface(context, AeriUi.SURFACE, 24)
        elevation = dp(5).toFloat()
        setPadding(dp(4), dp(3), dp(4), dp(3))
        addView(selection, FrameLayout.LayoutParams(dp(48), dp(44), Gravity.START))
        addView(LinearLayout(context).apply {
            addView(ai, LinearLayout.LayoutParams(dp(48), dp(44)))
            addView(web, LinearLayout.LayoutParams(dp(48), dp(44)))
        })
        visibility = View.GONE
    } }
    private val view by viewDelegate
    private var previousMode: Boolean? = null
    private val location = IntArray(2)
    private val stageLocation = IntArray(2)
    private var panel: AeriAiPanel? = null
    private var trackingLayout = false
    private val onLayout = ViewTreeObserver.OnGlobalLayoutListener { place() }

    fun show(webSelected: Boolean?, webAvailable: Boolean = false, panel: AeriAiPanel? = null) {
        if (this.panel !== panel) this.panel?.setBrowserBarTop(null)
        this.panel = panel
        trackLayout(webSelected != null || panel != null)
        if (webSelected == null) {
            if (viewDelegate.isInitialized()) view.visibility = View.GONE
            previousMode = null
            if (panel != null) place()
            return
        }
        if (view.parent == null) {
            stage.addView(view, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(14)
            })
        }
        if (previousMode != webSelected) {
            val direction = if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
            val x = if (webSelected) dp(48).toFloat() * direction else 0f
            if (previousMode != null && ValueAnimator.areAnimatorsEnabled()) {
                selection.animate().translationX(x).setDuration(230L)
                    .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f)).start()
            } else {
                selection.animate().cancel()
                selection.translationX = x
            }
            previousMode = webSelected
        }
        style(ai, !webSelected)
        style(web, webSelected)
        web.isEnabled = webAvailable
        web.alpha = if (webAvailable) 1f else 0.5f
        place()
    }

    fun destroy() {
        trackLayout(false)
        panel = null
        if (viewDelegate.isInitialized()) stage.removeView(view)
    }

    private fun trackLayout(track: Boolean) {
        if (trackingLayout == track) return
        trackingLayout = track
        if (track) stage.viewTreeObserver.addOnGlobalLayoutListener(onLayout)
        else stage.viewTreeObserver.removeOnGlobalLayoutListener(onLayout)
    }

    private fun place() {
        val insets = ViewCompat.getRootWindowInsets(stage)
        val typing = insets?.isVisible(WindowInsetsCompat.Type.ime()) == true
        val barTop = topOf(bar())
        panel?.setBrowserBarTop(if (typing) null else barTop)
        if (previousMode == null) return
        view.visibility = if (typing) View.GONE else View.VISIBLE
        if (typing) return
        stage.getLocationOnScreen(stageLocation)
        val dockTop = panel?.followUpDock?.let(::topOf)
        val safeBottom = insets?.getInsets(WindowInsetsCompat.Type.systemBars())?.bottom ?: 0
        val stageBottom = stageLocation[1] + stage.height
        val anchor = minOf(dockTop ?: stageBottom, barTop ?: stageBottom)
        val bottom = maxOf(stageBottom - anchor, safeBottom) + dp(9)
        val params = view.layoutParams as FrameLayout.LayoutParams
        if (params.bottomMargin != bottom) {
            params.bottomMargin = bottom
            view.layoutParams = params
        }
    }

    private fun topOf(anchor: View): Int? {
        if (!anchor.isShown || anchor.height == 0) return null
        anchor.getLocationOnScreen(location)
        return location[1]
    }

    private fun style(segment: ImageButton, selected: Boolean) {
        segment.isSelected = selected
        segment.imageTintList = ColorStateList.valueOf(
            if (selected) AeriUi.onPill(context) else AeriUi.color(context, AeriUi.MUTED),
        )
    }

    private fun dp(value: Int) = AeriUi.dp(context, value)
}

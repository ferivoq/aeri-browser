// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import org.chromium.components.browser_ui.bottomsheet.BottomSheetContent
import org.chromium.components.browser_ui.bottomsheet.BottomSheetType

/** Page controls use the browser sheet's drag, inset, and Back handling. */
internal abstract class AeriPageSheet(
    context: Context,
    private val title: Int,
    private val closedTitle: Int,
) : BottomSheetContent {
    protected val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val margin = AeriUi.dp(context, AeriUi.MARGIN)
        setPaddingRelative(margin, AeriUi.dp(context, AeriUi.GAP), margin, AeriUi.dp(context, 28))
    }
    private val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(body, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val backgroundColor = AeriUi.color(context, AeriUi.SURFACE)

    override fun getContentView(): View = scroll
    override fun getToolbarView(): View? = null
    override fun getVerticalScrollOffset() = scroll.scrollY
    @Deprecated("Used by Chromium when BottomSheetTypes is disabled")
    @Suppress("DEPRECATION")
    override fun getPriority() = BottomSheetContent.ContentPriority.HIGH
    override fun getSheetType(): BottomSheetType =
        BottomSheetType.Builder().setUserInitiated(true).setModal(true).build()
    override fun swipeToDismissEnabled() = true
    override fun coversBottomControls() = true
    override fun shouldKeepBrowserControlsVisible() = false
    override fun shouldRepositionSnackbars() = false
    override fun supportsPredictiveBackDismissal() = true
    override fun getOpeningAnimation() = BottomSheetContent.OpeningAnimation(
        AeriUi.SHEET_OPEN_DURATION_MS, AeriUi.sheetOpeningMotion(),
    )
    override fun getSheetBackgroundColorOverride() = backgroundColor
    override fun showHandlebar() = true
    override fun getHalfHeightRatio() = 0.60f
    override fun getFullHeightRatio() = BottomSheetContent.HeightMode.RESIZE_CONTENT.toFloat()
    override fun getMaxResizeContentHeightRatio() = 0.92f
    override fun getSheetHalfHeightAccessibilityStringId() = title
    override fun getSheetFullHeightAccessibilityStringId() = title
    override fun getSheetClosedAccessibilityStringId() = closedTitle
}

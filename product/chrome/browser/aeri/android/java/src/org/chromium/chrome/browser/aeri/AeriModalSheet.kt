// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.abs

/** A scrollable sheet with its own window so content can pass behind the system bars. */
internal class AeriModalSheet(
    private val activity: Activity,
    title: Int,
    private val scrimOpacity: Float = 0.4f,
    private val fitBelowStatusBar: Boolean = false,
    private val onClose: () -> Unit,
) {
    val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var statusInset = 0
    private val scroll = object : ScrollView(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            // A short sheet never meets the status bar. Only a full-height sheet needs this inset.
            val overlapsStatusBar = body.measuredHeight + paddingBottom >
                MeasureSpec.getSize(heightMeasureSpec) - statusInset
            val top = if (overlapsStatusBar) statusInset else 0
            if (top != paddingTop) {
                setPadding(paddingLeft, top, paddingRight, paddingBottom)
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
    }.apply {
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        addView(body, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val scrim = View(activity).apply {
        setBackgroundColor(Color.BLACK)
        alpha = 0f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { dismiss() }
    }
    private val sheet = object : FrameLayout(activity) {
        private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        private var startX = 0f
        private var startY = 0f
        private var canDrag = false
        private var dragging = false

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    canDrag = !closing && !scroll.canScrollVertically(-1)
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val delta = event.rawY - startY
                    if (canDrag && delta > touchSlop && delta > abs(event.rawX - startX)) {
                        dragging = true
                        startY += touchSlop
                        animate().cancel()
                        scrim.animate().cancel()
                        return true
                    }
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility") // This handles a drag. System Back also dismisses the sheet.
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!dragging) return super.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    translationY = (event.rawY - startY).coerceAtLeast(0f)
                    scrim.alpha = scrimOpacity * (1f - translationY / height).coerceIn(0f, 1f)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    if (event.actionMasked == MotionEvent.ACTION_UP && translationY > dp(68)) dismiss()
                    else animateTo(0f, scrimOpacity, 180L)
                }
            }
            return true
        }
    }.apply {
        isClickable = true
        background = AeriUi.surface(activity, AeriUi.SURFACE, AeriUi.PAGE_INFO_RADIUS, topOnly = true)
        clipToOutline = true
        visibility = View.INVISIBLE
        addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        ViewCompat.setAccessibilityPaneTitle(this, activity.getString(title))
    }
    private val root = FrameLayout(activity).apply {
        addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(sheet, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
    }
    private val dialog = AeriUi.dialog(activity)
    private var closing = false

    init {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            if (fitBelowStatusBar) {
                val params = sheet.layoutParams as FrameLayout.LayoutParams
                if (params.topMargin != safe.top) {
                    params.topMargin = safe.top
                    sheet.layoutParams = params
                }
            }
            val top = if (fitBelowStatusBar) 0 else safe.top
            if (statusInset != top) {
                statusInset = top
                scroll.requestLayout()
            }
            scroll.setPadding(safe.left, scroll.paddingTop, safe.right, safe.bottom)
            insets
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(root)
        dialog.setOnDismissListener { onClose() }
        dialog.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (closing) return
                sheet.animate().cancel()
                scrim.animate().cancel()
                sheet.translationY = sheet.height * 0.26f * backEvent.progress
                scrim.alpha = scrimOpacity * (1f - 0.6f * backEvent.progress)
            }

            override fun handleOnBackCancelled() {
                if (!closing) animateTo(0f, scrimOpacity, 180L)
            }

            override fun handleOnBackPressed() = dismiss()
        })
    }

    @Suppress("DEPRECATION") // Set transparent bars explicitly on Android versions before edge-to-edge enforcement.
    fun show(): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        val window = dialog.window ?: return false
        window.setBackgroundDrawable(AeriUi.surface(activity, Color.TRANSPARENT, 0))
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setWindowAnimations(0)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
        sheet.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                view: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                if (bottom <= top) return
                sheet.removeOnLayoutChangeListener(this)
                if (closing) return
                sheet.translationY = sheet.height.toFloat()
                sheet.visibility = View.VISIBLE
                animateTo(0f, scrimOpacity, 250L)
            }
        })
        dialog.show()
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = fitBelowStatusBar &&
                WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    .isAppearanceLightStatusBars
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.requestApplyInsets(root)
        return true
    }

    fun dismiss(animate: Boolean = true) {
        if (!animate) {
            sheet.animate().cancel()
            scrim.animate().cancel()
            dialog.dismiss()
        } else if (!closing) {
            closing = true
            animateTo(sheet.height.toFloat(), 0f, 205L) { dialog.dismiss() }
        }
    }

    fun syncStatusBarIcons() {
        if (!dialog.isShowing || !fitBelowStatusBar) return
        val window = dialog.window ?: return
        WindowCompat.getInsetsController(window, root).isAppearanceLightStatusBars =
            WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                .isAppearanceLightStatusBars
    }

    private fun animateTo(offset: Float, scrimAlpha: Float, duration: Long, end: (() -> Unit)? = null) {
        val easing = DecelerateInterpolator()
        sheet.animate().translationY(offset).setDuration(duration).setInterpolator(easing)
            .withEndAction { end?.invoke() }.start()
        scrim.animate().alpha(scrimAlpha).setDuration(duration).setInterpolator(easing).start()
    }

    private fun dp(size: Int) = AeriUi.dp(activity, size)
}

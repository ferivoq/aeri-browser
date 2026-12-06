// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import java.util.function.IntSupplier

/** Styles Chromium's find and snackbar widgets with the same tokens as the Aeri shell. */
object AeriFeedback {
    @JvmStatic
    fun hideOptionalToasts(context: Context) = AeriPreferences(context).hideOptionalToasts

    @JvmStatic
    fun styleSnackbar(surface: ViewGroup, message: TextView, action: TextView) {
        val context = surface.context
        surface.background = AeriUi.surface(context, AeriUi.SURFACE, 20).apply {
            setStroke(AeriUi.dp(context, 1), AeriUi.color(context, AeriUi.GROUP))
        }
        surface.minimumHeight = AeriUi.dp(context, 56)
        surface.setPaddingRelative(0, AeriUi.dp(context, 4), AeriUi.dp(context, 8), AeriUi.dp(context, 4))
        message.setTextColor(AeriUi.color(context, AeriUi.TEXT))
        message.textSize = 14f
        AeriUi.styleMessageAction(action)
    }

    @JvmStatic
    fun styleFind(
        activity: Activity,
        bar: ViewGroup,
        query: EditText,
        status: TextView,
        previous: ImageButton,
        next: ImageButton,
        close: ImageButton,
        divider: View,
        pageBottom: IntSupplier,
    ) {
        val host = bar.parent as FrameLayout
        val origin = IntArray(2)
        val display = Rect()
        fun dp(value: Int) = AeriUi.dp(activity, value)

        bar.background = AeriUi.surface(activity, AeriUi.SURFACE, 28).apply {
            setStroke(dp(1), AeriUi.color(activity, AeriUi.GROUP))
        }
        bar.elevation = dp(4).toFloat()
        bar.setPaddingRelative(0, 0, dp(5), 0)
        query.setTextColor(AeriUi.TEXT)
        query.setHintTextColor(AeriUi.MUTED)
        query.textSize = 17f
        query.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        query.textCursorDrawable = AeriUi.surface(activity, AeriUi.MUTED, 1).apply {
            setSize(dp(2), dp(21))
        }
        status.textSize = 13f
        (status.layoutParams as ViewGroup.MarginLayoutParams).marginEnd = dp(4)
        divider.visibility = View.GONE
        for ((button, icon) in listOf(
            previous to AeriUi.Icon.UP, next to AeriUi.Icon.UP, close to AeriUi.Icon.CLOSE,
        )) {
            val drawable = AeriUi.icon(activity, icon)
            button.setImageDrawable(drawable)
            button.imageTintList = ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(0x65ffffff, AeriUi.TEXT),
            )
            button.background = AeriUi.ripple(activity, Color.TRANSPARENT, 24)
            button.layoutParams.width = dp(AeriUi.TARGET)
            button.setPadding(0, 0, 0, 0)
            button.scaleType = ImageView.ScaleType.CENTER
        }
        next.rotation = 180f

        val keyboard = WindowInsetsCompat.Type.ime()
        var animatedImeBottom: Int? = null
        fun place() {
            if (bar.visibility != View.VISIBLE || host.width == 0) return
            val insets = ViewCompat.getRootWindowInsets(host)
            val safe = insets?.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            host.getLocationOnScreen(origin)
            host.getWindowVisibleDisplayFrame(display)
            val hostBottom = origin[1] + host.height
            val imeBottom = animatedImeBottom ?: insets?.getInsets(keyboard)?.bottom ?: 0
            val bottom = if (imeBottom > (safe?.bottom ?: 0)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    activity.windowManager.currentWindowMetrics.bounds.bottom - imeBottom
                } else {
                    display.bottom
                }
            } else {
                val viewportBottom = pageBottom.asInt
                if (viewportBottom > 0) minOf(display.bottom, viewportBottom) else display.bottom
            }
            val offset = (bottom - hostBottom).coerceAtMost(0).toFloat()
            if (bar.translationY != offset) bar.translationY = offset
            val params = bar.layoutParams as FrameLayout.LayoutParams
            val left = dp(AeriUi.MARGIN) + (safe?.left ?: 0)
            val right = dp(AeriUi.MARGIN) + (safe?.right ?: 0)
            val width = (host.width - left - right).coerceIn(0, dp(560))
            if (params.width != width || params.leftMargin != left || params.rightMargin != right) {
                params.width = width
                params.height = dp(56)
                params.gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
                params.leftMargin = left
                params.rightMargin = right
                params.bottomMargin = dp(AeriUi.GAP)
                bar.layoutParams = params
            }
        }
        val placement = ViewTreeObserver.OnPreDrawListener {
            place()
            true
        }
        bar.viewTreeObserver.addOnPreDrawListener(placement)
        bar.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                view.viewTreeObserver.addOnPreDrawListener(placement)
            }

            override fun onViewDetachedFromWindow(view: View) {
                view.viewTreeObserver.removeOnPreDrawListener(placement)
            }
        })
        ViewCompat.setWindowInsetsAnimationCallback(bar, object :
            WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onProgress(
                insets: WindowInsetsCompat,
                runningAnimations: List<WindowInsetsAnimationCompat>,
            ): WindowInsetsCompat {
                if (runningAnimations.any { it.typeMask and keyboard != 0 }) {
                    animatedImeBottom = insets.getInsets(keyboard).bottom
                    place()
                }
                return insets
            }

            override fun onEnd(animation: WindowInsetsAnimationCompat) {
                if (animation.typeMask and keyboard != 0) {
                    animatedImeBottom = null
                    place()
                }
            }
        })
    }

    @JvmStatic
    fun findStatusColor(failed: Boolean) = if (failed) 0xffffb4b0.toInt() else AeriUi.MUTED
}

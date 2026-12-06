// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.WindowCompat
import org.chromium.components.browser_ui.widget.chips.ChipView

/** Aeri surfaces for Chromium's download controls and message. */
object AeriDownloadStyle {
    @JvmStatic
    @Suppress("DEPRECATION") // Activity transitions before Android 14.
    fun opening(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(
                Activity.OVERRIDE_TRANSITION_OPEN, R.anim.aeri_library_enter, R.anim.aeri_library_hold,
            )
            activity.overrideActivityTransition(
                Activity.OVERRIDE_TRANSITION_CLOSE, R.anim.aeri_library_hold, R.anim.aeri_library_exit,
            )
        } else {
            activity.overridePendingTransition(R.anim.aeri_library_enter, R.anim.aeri_library_hold)
        }
    }

    @JvmStatic
    @Suppress("DEPRECATION")
    fun closing(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overridePendingTransition(R.anim.aeri_library_hold, R.anim.aeri_library_exit)
        }
    }

    @JvmStatic
    @Suppress("DEPRECATION") // Android still uses window colors when edge-to-edge is off.
    fun systemBars(activity: Activity, setWindowColors: Boolean) {
        val window = activity.window
        if (setWindowColors) {
            val surface = surfaceColor(activity)
            window.statusBarColor = surface
            window.navigationBarColor = surface
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    @JvmStatic
    fun banner(surface: View, title: TextView, description: TextView, action: TextView, close: ImageView) {
        val context = surface.context
        surface.background = AeriUi.surface(context, AeriUi.SURFACE, 24).apply {
            setStroke(AeriUi.dp(context, 1), AeriUi.color(context, AeriUi.GROUP))
        }
        title.setTextColor(AeriUi.color(context, AeriUi.TEXT))
        title.textSize = 15f
        description.setTextColor(AeriUi.color(context, AeriUi.MUTED))
        description.textSize = 13f
        AeriUi.styleMessageAction(action)
        close.imageTintList = ColorStateList.valueOf(AeriUi.color(context, AeriUi.MUTED))
    }

    @JvmStatic fun surfaceColor(context: Context) = AeriUi.color(context, AeriUi.SURFACE)

    @JvmStatic fun titleColor(view: View) = AeriUi.color(view.context, AeriUi.TEXT)

    @JvmStatic fun foreground(context: Context) = AeriUi.color(context, AeriUi.TEXT)

    @JvmStatic fun fileIconBackground(context: Context): Drawable = AeriUi.surface(context, AeriUi.FIELD, 10)

    @JvmStatic fun secondaryText(view: TextView) {
        view.setTextColor(AeriUi.color(view.context, AeriUi.MUTED))
        view.textSize = 13f
    }

    @JvmStatic fun empty(icon: ImageView, title: TextView, description: TextView) {
        val context = icon.context
        val size = AeriUi.dp(context, AeriUi.TARGET)
        icon.layoutParams = icon.layoutParams.apply {
            width = size
            height = size
        }
        icon.setImageDrawable(AeriUi.icon(context, AeriUi.Icon.DOWNLOAD))
        icon.scaleType = ImageView.ScaleType.CENTER
        icon.background = AeriUi.surface(context, AeriUi.GROUP, 16)
        title.setTextColor(titleColor(title))
        title.textSize = 16f
        description.visibility = View.GONE
    }

    @JvmStatic fun filter(chip: ChipView) {
        val context = chip.context
        val states = arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf())
        chip.setBackgroundTintList(ColorStateList(states, intArrayOf(
            AeriUi.color(context, AeriUi.FIELD), AeriUi.color(context, AeriUi.GROUP),
        )))
        val text = ColorStateList(states, intArrayOf(
            AeriUi.color(context, AeriUi.TEXT), AeriUi.color(context, AeriUi.MUTED),
        ))
        chip.setTextColor(text)
        chip.setIconTint(text)
        chip.setBorder(0, null)
    }

    @JvmStatic fun row(view: View, title: TextView?, caption: TextView?, warning: Boolean) {
        val context = view.context
        view.background = AeriUi.ripple(context, AeriUi.GROUP, 16)
        title?.apply {
            setTextColor(AeriUi.color(context, AeriUi.TEXT))
            textSize = 16f
        }
        if (!warning) caption?.let(::secondaryText)
    }

    @JvmStatic fun action(view: ImageView, filled: Boolean = false) {
        view.imageTintList = ColorStateList.valueOf(titleColor(view))
        view.background = AeriUi.ripple(view.context, if (filled) AeriUi.FIELD else Color.TRANSPARENT, 24)
    }

    @JvmStatic fun progress(view: ProgressBar) {
        val context = view.context
        view.progressDrawable = LayerDrawable(arrayOf(
            AeriUi.surface(context, AeriUi.FIELD, 4),
            ClipDrawable(AeriUi.surface(context, AeriUi.MUTED, 4),
                Gravity.START, ClipDrawable.HORIZONTAL),
        )).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
        view.indeterminateTintList = ColorStateList.valueOf(AeriUi.color(context, AeriUi.MUTED))
    }
}

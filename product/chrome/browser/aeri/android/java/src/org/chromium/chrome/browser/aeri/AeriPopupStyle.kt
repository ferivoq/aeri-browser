// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import org.chromium.components.browser_ui.bottomsheet.BottomSheetContent

/** Styles browser-owned surfaces while their presenters retain the native actions. */
object AeriPopupStyle {
    /** A modal preview that temporarily covers Aeri's browser controls. */
    interface BarCoveringSheet

    @JvmStatic fun enabled(context: Context) = org.chromium.base.ContextUtils.isAeriBrowser(context)
    @JvmStatic fun surface(context: Context) = AeriUi.color(context, AeriUi.SURFACE)
    @JvmStatic fun separator(context: Context) = AeriUi.color(context, AeriUi.GROUP)
    @JvmStatic fun foreground(context: Context) = AeriUi.color(context, AeriUi.TEXT)
    @JvmStatic fun secondary(context: Context) = AeriUi.color(context, AeriUi.MUTED)
    @JvmStatic fun accent(context: Context) = AeriUi.accent(context)

    @JvmStatic
    fun previewHeader(context: Context) =
        AeriUi.surface(context, AeriUi.SURFACE, AeriUi.PAGE_INFO_RADIUS, topOnly = true)

    @JvmStatic
    fun previewFrame(context: Context) = AeriUi.surface(context, AeriUi.GROUP, 18)

    @JvmStatic
    fun previewInset(context: Context) = AeriUi.dp(context, 14)

    @JvmStatic
    fun previewOpening() = BottomSheetContent.OpeningAnimation(
        AeriUi.SHEET_OPEN_DURATION_MS, AeriUi.sheetOpeningMotion(),
    )

    @JvmStatic
    @JvmName("previewButton")
    internal fun previewButton(button: ImageView, icon: AeriUi.Icon, action: Runnable) {
        val context = button.context
        button.background = AeriUi.ripple(context, Color.TRANSPARENT, 24)
        button.setImageDrawable(AeriUi.icon(context, icon, 22))
        button.imageTintList = ColorStateList.valueOf(foreground(context))
        button.setOnClickWithHaptic { action.run() }
    }

    @JvmStatic
    fun styleModal(root: ViewGroup) {
        val context = root.context
        root.background = AeriUi.surface(context, AeriUi.SURFACE, 28)
        root.clipToOutline = true
        styleContent(root, modal = true)
    }

    @JvmStatic
    fun styleMenu(menu: View, list: ViewGroup) {
        if (!enabled(menu.context)) return
        val box = list.parent as View
        box.background = AeriUi.surface(menu.context, AeriUi.SURFACE, 22)
        box.clipToOutline = true
        list.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View, child: View) {
                styleContent(child, modal = false)
            }

            override fun onChildViewRemoved(parent: View, child: View) = Unit
        })
        for (index in 0 until list.childCount) styleContent(list.getChildAt(index), modal = false)
    }

    private fun styleContent(view: View, modal: Boolean) {
        val context = view.context
        when (view) {
            is CompoundButton -> {
                view.setTextColor(textColors(context, foreground(context)))
                view.buttonTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(accent(context), secondary(context)),
                )
            }
            is Button -> {
                view.setTextColor(textColors(context, foreground(context)))
                if (modal) {
                    view.backgroundTintList = ColorStateList(
                        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                        intArrayOf(separator(context), AeriUi.color(context, AeriUi.FIELD)),
                    )
                }
            }
            is EditText -> {
                view.setTextColor(foreground(context))
                view.setHintTextColor(secondary(context))
                view.backgroundTintList = ColorStateList.valueOf(accent(context))
            }
            is TextView -> {
                view.setTextColor(textColors(context, foreground(context)))
                view.setLinkTextColor(accent(context))
            }
            is ImageButton -> view.imageTintList = textColors(context, foreground(context))
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) styleContent(view.getChildAt(index), modal)
        }
    }

    private fun textColors(context: Context, color: Int) = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(secondary(context), color),
    )
}

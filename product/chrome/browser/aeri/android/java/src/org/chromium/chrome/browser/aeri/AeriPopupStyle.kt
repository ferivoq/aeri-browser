// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.chromium.components.browser_ui.bottomsheet.BottomSheetContent
import org.chromium.components.browser_ui.modaldialog.R as ModalResources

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
        val content = root.findViewById<View>(R.id.aeri_download_location_content) ?: return
        val fields = content.getTag(R.id.aeri_download_location_content) as DownloadFields
        root.background = AeriUi.surface(context, AeriUi.SURFACE, 32, topOnly = true)
        if (!fields.handlesNavigationInsets) {
            fields.handlesNavigationInsets = true
            val bottomPadding = root.paddingBottom
            ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
                val navigationBottom = if (insets.isVisible(WindowInsetsCompat.Type.ime())) 0
                    else insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                // The card paints behind the navigation bar. Its buttons stay above the inset.
                view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight,
                    bottomPadding + navigationBottom)
                insets
            }
            ViewCompat.requestApplyInsets(root)
        }
        fields.title.textSize = 21f
        fields.title.setTypeface(fields.title.typeface, Typeface.BOLD)
        fields.subtitle.textSize = 14f
        fields.subtitle.setTextColor(secondary(context))

        fields.name.apply {
            styleDownloadFieldRow(parent as LinearLayout)
            backgroundTintList = null
            background = AeriUi.surface(context, AeriUi.GROUP, 14)
            textSize = 15f
            minimumHeight = AeriUi.dp(context, 48)
            setPaddingRelative(AeriUi.dp(context, 12), 0, AeriUi.dp(context, 12), 0)
        }
        fields.folder.apply {
            (parent as LinearLayout).apply {
                styleDownloadFieldRow(this)
                val spacing = layoutParams as LinearLayout.LayoutParams
                spacing.topMargin = AeriUi.dp(context, 8)
                layoutParams = spacing
            }
            backgroundTintList = null
            background = LayerDrawable(arrayOf(
                AeriUi.surface(context, AeriUi.GROUP, 14),
                AeriUi.icon(context, AeriUi.Icon.DOWN, 18),
            )).apply {
                val iconSize = AeriUi.dp(context, 18)
                setLayerGravity(1, Gravity.END or Gravity.CENTER_VERTICAL)
                setLayerSize(1, iconSize, iconSize)
                setLayerInsetRelative(1, 0, 0, AeriUi.dp(context, 12), 0)
            }
            minimumHeight = AeriUi.dp(context, 48)
            setPaddingRelative(AeriUi.dp(context, 12), 0, AeriUi.dp(context, 38), 0)
            setPopupBackgroundDrawable(AeriUi.surface(context, AeriUi.GROUP, 14))
        }
        root.findViewById<Button>(ModalResources.id.positive_button)?.let { downloadAction(it, true) }
        root.findViewById<Button>(ModalResources.id.negative_button)?.let { downloadAction(it, false) }
    }

    private fun styleDownloadFieldRow(row: LinearLayout) {
        row.gravity = Gravity.CENTER_VERTICAL
        val tint = ColorStateList.valueOf(secondary(row.context))
        for (index in 0 until row.childCount) {
            (row.getChildAt(index) as? ImageView)?.imageTintList = tint
        }
    }

    private class DownloadFields(
        val title: TextView, val subtitle: TextView, val name: EditText, val folder: Spinner,
    ) {
        var handlesNavigationInsets = false
    }

    @JvmStatic
    fun prepareDownloadLocation(
        content: View, title: TextView, subtitle: TextView, name: EditText, folder: Spinner,
    ) {
        content.id = R.id.aeri_download_location_content
        content.setTag(content.id, DownloadFields(title, subtitle, name, folder))
    }

    @Suppress("DEPRECATION") // Match the sheet surface on pre-edge-to-edge devices.
    @JvmStatic
    fun styleDownloadLocationWindow(dialog: Dialog) {
        val window = dialog.window ?: return
        val context = dialog.context
        val host = dialog.findViewById<FrameLayout>(android.R.id.content) ?: return
        val panel = host.findViewById<View>(ModalResources.id.modal_dialog_view) ?: return
        panel.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)
        panel.isClickable = true
        host.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        host.setOnClickListener { dialog.cancel() }
        ViewCompat.setOnApplyWindowInsetsListener(host) { view, insets ->
            val safeTop = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout(),
            ).top
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            view.setPadding(0, safeTop, 0, keyboard)
            insets
        }
        window.setBackgroundDrawable(AeriUi.surface(context, Color.TRANSPARENT, 0))
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        window.setWindowAnimations(R.style.AeriDownloadSheetAnimation)
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0.4f)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN,
        )
        window.isNavigationBarContrastEnforced = false
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = false
    }

    private fun downloadAction(button: Button, primary: Boolean) = with(button) {
        val fill = if (primary) accent(context) else AeriUi.color(context, AeriUi.GROUP)
        val colors = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
        backgroundTintList = null
        background = AeriUi.ripple(context, fill, 24).apply {
            (getDrawable(0) as android.graphics.drawable.GradientDrawable).color =
                ColorStateList(colors, intArrayOf(separator(context), fill))
        }
        minimumHeight = AeriUi.dp(context, 44)
        textSize = 14f
        isAllCaps = false
        setTextColor(textColors(context, if (primary) AeriUi.onAccent(context) else foreground(context)))
        setPaddingRelative(AeriUi.dp(context, 18), 0, AeriUi.dp(context, 18), 0)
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

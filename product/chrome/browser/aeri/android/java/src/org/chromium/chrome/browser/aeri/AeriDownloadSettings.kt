// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.function.Consumer

/** Download preferences shown over the library and backed by the browser's profile settings. */
class AeriDownloadSettings private constructor(
    private val activity: Activity,
    private val actions: Actions,
) {
    data class Location(val name: String, val path: String?, val freeSpace: String, val available: Boolean)
    data class Toggle(val checked: Boolean, val managed: Boolean, val summary: String?)

    interface Actions {
        fun currentDirectory(): String
        fun loadDirectories(result: Consumer<List<Location>>)
        fun setDirectory(path: String)
        fun locationPrompt(): Toggle
        fun setLocationPrompt(enabled: Boolean)
        fun autoOpenPdf(): Toggle?
        fun setAutoOpenPdf(enabled: Boolean)
    }

    private val dialog = ComponentDialog(activity, android.R.style.Theme_Material_NoActionBar)
    private val root = column().apply { setBackgroundColor(AeriUi.color(activity, AeriUi.SURFACE)) }
    private var showingLocations = false
    private var generation = 0

    companion object {
        @JvmStatic
        fun show(activity: Activity, actions: Actions) {
            if (!activity.isFinishing && !activity.isDestroyed) AeriDownloadSettings(activity, actions).show()
        }
    }

    @Suppress("DEPRECATION") // Older Android versions use the explicit window bar colors.
    private fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setOwnerActivity(activity)
        val window = dialog.window ?: return
        window.setBackgroundDrawable(AeriUi.surface(activity, Color.TRANSPARENT, 0))
        window.setWindowAnimations(R.style.AeriLibraryWindowAnimation)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            root.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        dialog.setContentView(root)
        dialog.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })
        dialog.show()
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        render(animate = false)
        ViewCompat.requestApplyInsets(root)
    }

    private fun back() {
        if (!showingLocations) {
            dialog.dismiss()
            return
        }
        showingLocations = false
        render(animate = true)
    }

    private fun render(animate: Boolean) {
        val token = ++generation
        root.removeAllViews()
        val title = AeriUi.text(activity, 22f).apply {
            setText(if (showingLocations) R.string.aeri_download_location else R.string.aeri_download_settings)
        }
        val back = AeriUi.button(activity, AeriUi.Icon.BACK, R.string.aeri_go_back_settings, onClick = ::back)
        root.addView(AeriUi.libraryHeader(activity, title, back), AeriUi.libraryHeaderParams(activity))
        val group = column().apply {
            background = AeriUi.surface(activity, AeriUi.GROUP, 16)
            clipToOutline = true
        }
        root.addView(ScrollView(activity).apply {
            setPaddingRelative(dp(AeriUi.MARGIN), 0, dp(AeriUi.MARGIN), dp(20))
            addView(group, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        if (showingLocations) {
            addRow(group, row(activity.getString(R.string.aeri_loading), null))
            actions.loadDirectories { locations ->
                if (dialog.isShowing && token == generation) renderLocations(group, locations)
            }
        } else {
            val location = row(activity.getString(R.string.aeri_download_location),
                actions.currentDirectory().takeIf(String::isNotBlank))
            location.addView(ImageView(activity).apply {
                setImageDrawable(AeriUi.icon(activity, AeriUi.Icon.FORWARD, 20))
                scaleType = ImageView.ScaleType.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(32), dp(40)))
            location.setOnClickWithHaptic { openLocations() }
            addRow(group, location)
            val prompt = actions.locationPrompt().copy(
                summary = activity.getString(R.string.aeri_ask_download_location_description),
            )
            addSwitch(group, R.string.aeri_ask_download_location, prompt, actions::setLocationPrompt)
            actions.autoOpenPdf()?.let { toggle ->
                addSwitch(group, R.string.aeri_auto_open_download_pdf, toggle, actions::setAutoOpenPdf)
            }
        }
        if (animate) {
            group.alpha = 0f
            group.translationX = dp(if (showingLocations) 18 else -18).toFloat()
            group.animate().alpha(1f).translationX(0f).setDuration(220).start()
        }
    }

    private fun openLocations() {
        showingLocations = true
        render(animate = true)
    }

    private fun renderLocations(group: LinearLayout, locations: List<Location>) {
        group.removeAllViews()
        if (locations.isEmpty()) {
            addRow(group, row(activity.getString(R.string.aeri_download_no_locations), null))
            return
        }
        val current = actions.currentDirectory()
        for (location in locations) {
            val option = row(location.name, listOfNotNull(location.path, location.freeSpace.takeIf(String::isNotEmpty))
                .joinToString("\n").takeIf(String::isNotEmpty))
            val radio = AeriUi.radioButton(activity).apply {
                isChecked = location.path != null && location.path == current
                buttonTintList = android.content.res.ColorStateList.valueOf(AeriUi.accent(activity))
                contentDescription = location.name
            }
            val path = location.path
            if (path != null && location.available) {
                val select = View.OnClickListener {
                    actions.setDirectory(path)
                    back()
                }
                radio.setOnClickListener(select)
                option.setOnClickListener(select)
            } else {
                AeriUi.enable(option, false)
                radio.isEnabled = false
            }
            option.addView(radio, LinearLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET)))
            addRow(group, option)
        }
    }

    private fun addSwitch(group: LinearLayout, label: Int, value: Toggle, change: (Boolean) -> Unit) {
        val text = activity.getString(label)
        val summary = if (value.managed) activity.getString(R.string.aeri_managed_by_organization) else value.summary
        val row = row(text, summary)
        val control = Switch(activity).apply {
            contentDescription = text
            isChecked = value.checked
            isEnabled = !value.managed
            AeriUi.styleSwitch(activity, this)
            setOnCheckedChangeListener { _, enabled -> change(enabled) }
        }
        if (!value.managed) row.setOnClickWithHaptic { control.isChecked = !control.isChecked }
        row.addView(control, LinearLayout.LayoutParams(WRAP_CONTENT, dp(AeriUi.TARGET)))
        addRow(group, row)
    }

    private fun row(label: String, summary: String?) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(60)
        background = AeriUi.ripple(activity, Color.TRANSPARENT, 12)
        setPaddingRelative(dp(16), dp(10), dp(16), dp(10))
        addView(column().apply {
            addView(AeriUi.text(activity, 16f).apply { text = label })
            if (summary != null) addView(AeriUi.text(activity, 13f, AeriUi.MUTED).apply { text = summary })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
    }

    private fun addRow(group: LinearLayout, row: View) {
        if (group.getChildAt(0) != null) {
            group.addView(View(activity).apply { setBackgroundColor(AeriUi.color(activity, AeriUi.SURFACE)) },
                LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
        }
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun dp(value: Int) = AeriUi.dp(activity, value)
}

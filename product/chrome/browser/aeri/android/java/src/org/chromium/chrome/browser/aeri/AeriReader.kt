// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import kotlin.math.roundToInt
import org.json.JSONObject
import java.util.Locale

/** Applies reading preferences to Chromium’s distilled document. */
@SuppressLint("UseKtx")
class AeriReader(private val context: Context) {
    private val prefs by lazy { context.getSharedPreferences("aeri_reader", Context.MODE_PRIVATE) }

    private enum class Palette(val label: Int, val background: Int, val text: Int, val link: Int) {
        DEVICE(R.string.aeri_reader_device, 0, 0, 0),
        LIGHT(R.string.aeri_reader_light, 0xfffaf8f4.toInt(), 0xff242320.toInt(), 0xff174a88.toInt()),
        SEPIA(R.string.aeri_reader_sepia, 0xfff3e6ce.toInt(), 0xff3b2b1b.toInt(), 0xff744120.toInt()),
        DARK(R.string.aeri_reader_dark, 0xff1d2026.toInt(), 0xffe8e9ec.toInt(), 0xffa9caff.toInt()),
        CONTRAST(R.string.aeri_reader_contrast, 0xff141414.toInt(), 0xfff7f7f7.toInt(), 0xffffdf8f.toInt()),
        ROSE(R.string.aeri_reader_rose, 0xfff8e4e9.toInt(), 0xff38262c.toInt(), 0xff81314c.toInt()),
        SKY(R.string.aeri_reader_sky, 0xffe2eff8.toInt(), 0xff233440.toInt(), 0xff235d82.toInt()),
        SAGE(R.string.aeri_reader_sage, 0xffe5eee2.toInt(), 0xff253627.toInt(), 0xff316239.toInt()),
    }
    private enum class Face(val label: Int, val css: String) {
        SANS(R.string.aeri_reader_sans, "sans-serif"),
        SERIF(R.string.aeri_reader_serif, "serif"),
        MONO(R.string.aeri_reader_mono, "monospace"),
    }
    private enum class Width(val label: Int, val characters: Int, val margin: Int) {
        NARROW(R.string.aeri_reader_narrow, 53, 26),
        COMFORTABLE(R.string.aeri_reader_comfortable, 66, 19),
        WIDE(R.string.aeri_reader_wide, 80, 12),
    }

    private var palette
        get() = Palette.entries.getOrElse(prefs.getInt("palette", 0)) { Palette.DEVICE }
        set(value) = prefs.edit().putInt("palette", value.ordinal).apply()
    private var face
        get() = Face.entries.getOrElse(prefs.getInt("face", 1)) { Face.SERIF }
        set(value) = prefs.edit().putInt("face", value.ordinal).apply()
    private var width
        get() = Width.entries.getOrElse(prefs.getInt("width", 1)) { Width.COMFORTABLE }
        set(value) = prefs.edit().putInt("width", value.ordinal).apply()
    private var size
        get() = prefs.getInt("size", 19).coerceIn(14, 32)
        set(value) = prefs.edit().putInt("size", value.coerceIn(14, 32)).apply()
    private var spacing
        get() = prefs.getInt("spacing", 16).coerceIn(13, 22)
        set(value) = prefs.edit().putInt("spacing", value.coerceIn(13, 22)).apply()

    internal data class Appearance(
        val palette: String, val face: String, val width: String, val size: Int, val spacing: Int,
    )

    internal fun backupAppearance() = Appearance(palette.name, face.name, width.name, size, spacing)

    internal fun restoreAppearance(appearance: Appearance) {
        Palette.entries.firstOrNull { it.name == appearance.palette }?.let { palette = it }
        Face.entries.firstOrNull { it.name == appearance.face }?.let { face = it }
        Width.entries.firstOrNull { it.name == appearance.width }?.let { width = it }
        size = appearance.size
        spacing = appearance.spacing
    }

    fun pageColor() = palette.background.takeIf { it != 0 } ?: AeriUi.color(context, AeriUi.PRIVATE_SURFACE)

    internal fun textColor() = palette.text.takeIf { it != 0 } ?: AeriUi.color(context, AeriUi.TEXT)

    private fun hex(value: Int) = String.format(Locale.ROOT, "#%06x", value and 0xffffff)

    internal fun appearanceScript(): String {
        val selected = palette
        val fg = textColor()
        val link = selected.link.takeIf { it != 0 } ?: AeriUi.accent(context)
        val css = """
            html,body,#content-wrap { background: ${hex(pageColor())} !important; color: ${hex(fg)} !important; }
            body #main-content {
              box-sizing: border-box; width: 100%; max-width: ${width.characters}ch !important;
              margin: 0 auto !important; padding: 18px ${width.margin}px 28px !important;
              font-family: ${face.css} !important; font-size: ${size}px !important; line-height: ${spacing / 10f} !important;
              color: ${hex(fg)} !important;
            }
            #content, #content p, #content li { font-family: inherit !important; line-height: inherit !important; }
            #content p, #content li, #article-header { color: ${hex(fg)} !important; }
            #article-header { box-sizing: border-box; padding-inline-end: 44px; }
            #content a, #article-header a { color: ${hex(link)} !important; }
            #content img { max-width: 100%; height: auto; }
            #settings-container { display: none !important; }
        """.trimIndent()
        return """
            (() => {
                if (location.protocol !== 'chrome-distiller:' || !document.head) return false;
                if (!globalThis.aeriReaderStyles) {
                    globalThis.aeriReaderStyles = new CSSStyleSheet();
                    document.adoptedStyleSheets = [...document.adoptedStyleSheets, globalThis.aeriReaderStyles];
                }
                globalThis.aeriReaderStyles.replaceSync(${JSONObject.quote(css)});
                return true;
            })();
        """.trimIndent()
    }

    private var popup: PopupWindow? = null

    fun dismissMenu() { popup?.dismiss() }

    internal fun showMenu(anchor: View, windowRoot: View, onChange: () -> Unit, exit: (() -> Unit)?) {
        if (popup?.isShowing == true || !windowRoot.isAttachedToWindow) return
        val visible = Rect()
        windowRoot.getWindowVisibleDisplayFrame(visible)
        if (visible.isEmpty) return
        val menu = Menu(onChange, exit)
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(menu.body)
        }
        val panel = PopupWindow(scroll, minOf(dp(254), visible.width() - dp(16)), WRAP_CONTENT, true)
        popup = panel
        panel.setBackgroundDrawable(menu.paper)
        panel.elevation = dp(8).toFloat()
        panel.isOutsideTouchable = true
        panel.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        panel.setOnDismissListener { if (popup === panel) popup = null }
        ViewCompat.setAccessibilityPaneTitle(scroll, context.getString(R.string.aeri_reader_appearance))
        if (anchor.isShown && anchor.getGlobalVisibleRect(Rect())) {
            panel.showAsDropDown(anchor, 0, dp(4), Gravity.END)
        } else {
            panel.showAtLocation(windowRoot, Gravity.TOP or Gravity.END, dp(16), visible.top + dp(12))
        }
    }

    private inner class Menu(private val changed: () -> Unit, private val exit: (() -> Unit)?) {
        val paper = GradientDrawable().apply { cornerRadius = dp(24).toFloat() }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }

        init { main(); applyInk(body) }

        private fun applyInk(view: View) {
            val ink = textColor()
            val surface = ColorUtils.blendARGB(pageColor(), ink, .055f)
            if (view === body) paper.setColor(surface)
            (view.background as? RippleDrawable)?.setColor(ColorStateList.valueOf(ColorUtils.setAlphaComponent(ink, 32)))
            when (view) {
                is ViewGroup -> for (i in 0 until view.childCount) applyInk(view.getChildAt(i))
                is ImageButton -> view.imageTintList = ColorStateList.valueOf(ink)
                is TextView -> if (view.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO) {
                    view.setTextColor(if (ViewCompat.isAccessibilityHeading(view)) ColorUtils.blendARGB(ink, surface, .25f) else ink)
                    view.compoundDrawableTintList = ColorStateList.valueOf(ink)
                }
                else -> view.setBackgroundColor(ColorUtils.blendARGB(surface, ink, .15f))
            }
        }

        private fun changePage(build: () -> Unit) {
            body.animate().cancel()
            body.removeAllViews()
            build()
            applyInk(body)
            if (ValueAnimator.areAnimatorsEnabled()) {
                body.alpha = 0.65f
                body.translationY = dp(4).toFloat()
                body.animate().alpha(1f).translationY(0f).setDuration(150L).start()
            }
        }

        private fun main() {
            row(R.string.aeri_reader_font, context.getString(face.label), AeriUi.Icon.FORWARD) {
                changePage(::fonts)
            }
            heading(R.string.aeri_reader_colors)
            val samples = mutableMapOf<Palette, TextView>()
            fun updateSwatches() {
                samples.forEach { (item, sample) ->
                    val selected = item == palette
                    sample.isSelected = selected
                    val holder = sample.parent as FrameLayout
                    holder.isSelected = selected
                    holder.background = AeriUi.ripple(context, if (selected) ColorUtils.blendARGB(pageColor(), textColor(), .17f)
                        else Color.TRANSPARENT, 14)
                }
            }
            for (line in Palette.entries.chunked(4)) {
                val strip = LinearLayout(context)
                for (item in line) {
                    val cell = FrameLayout(context).apply {
                        isFocusable = true
                        contentDescription = context.getString(item.label)
                        setOnClickWithHaptic { palette = item; updateSwatches(); applyInk(body); changed() }
                    }
                    val bg = item.background.takeUnless { it == 0 } ?: AeriUi.color(context, AeriUi.PRIVATE_SURFACE)
                    val fg = item.text.takeUnless { it == 0 } ?: AeriUi.color(context, AeriUi.TEXT)
                    val sample = AeriUi.text(context, 14f).apply {
                        text = "A"
                        typeface = Typeface.SERIF
                        gravity = Gravity.CENTER
                        setTextColor(fg)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(bg)
                            setStroke(dp(1), ColorUtils.setAlphaComponent(fg, 90))
                        }
                    }
                    cell.addView(sample, FrameLayout.LayoutParams(dp(27), dp(27), Gravity.CENTER))
                    strip.addView(cell, LinearLayout.LayoutParams(0, dp(48), 1f))
                    samples[item] = sample
                }
                body.addView(strip)
            }
            updateSwatches()
            stepper(R.string.aeri_reader_text_size, R.string.aeri_reader_decrease_size, R.string.aeri_reader_increase_size,
                { size }, 14..32, { percent((it * 100f / 19).roundToInt()) }) { size = it }
            divider()
            row(R.string.aeri_reader_layout, null, AeriUi.Icon.FORWARD) { changePage(::layout) }
            exit?.let { leave ->
                row(R.string.aeri_reader_exit, null, AeriUi.Icon.READER) { dismissMenu(); leave() }
            }
        }

        private fun fonts() {
            returnRow(R.string.aeri_reader_font)
            for (item in Face.entries) {
                val choice = row(item.label, null, if (item == face) AeriUi.Icon.CHECK else null) {
                    face = item
                    changed()
                    changePage(::main)
                }
                choice.typeface = Typeface.create(item.css, Typeface.NORMAL)
                choice.isSelected = item == face
            }
        }

        private fun layout() {
            returnRow(R.string.aeri_reader_layout)
            heading(R.string.aeri_reader_width)
            val choices = mutableMapOf<Width, TextView>()
            for (item in Width.entries) {
                choices[item] = row(item.label, null, null) {
                    width = item
                    choices.forEach { (option, button) -> markWidth(button, option == width) }
                    changed()
                }.also { markWidth(it, item == width) }
            }
            heading(R.string.aeri_reader_line_spacing)
            stepper(R.string.aeri_reader_line_spacing, R.string.aeri_reader_decrease_spacing,
                R.string.aeri_reader_increase_spacing, { spacing }, 13..22, { percent(it * 10) }) { spacing = it }
        }

        private fun markWidth(button: TextView, selected: Boolean) {
            button.isSelected = selected
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                if (selected) AeriUi.icon(context, AeriUi.Icon.CHECK) else null, null)
        }

        private fun row(label: Int, detail: String?, icon: AeriUi.Icon?, action: () -> Unit) =
            AeriUi.text(context, 15f).apply {
                val name = context.getString(label)
                text = if (detail == null) name else SpannableString(name + "\n" + detail).apply {
                    setSpan(RelativeSizeSpan(.84f), name.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPaddingRelative(dp(12), dp(6), dp(10), dp(6))
                minimumHeight = dp(48)
                isFocusable = true
                background = AeriUi.ripple(context, Color.TRANSPARENT, 14)
                setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, icon?.let { AeriUi.icon(context, it) }, null)
                setOnClickWithHaptic { action() }
                body.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }

        private fun returnRow(label: Int) {
            val back = row(label, null, null) { changePage(::main) }
            back.setCompoundDrawablesRelativeWithIntrinsicBounds(AeriUi.icon(context, AeriUi.Icon.BACK), null, null, null)
            back.compoundDrawablePadding = dp(8)
            divider()
        }

        private fun heading(label: Int) {
            body.addView(AeriUi.text(context, 13f, AeriUi.MUTED).apply {
                setText(label)
                setPaddingRelative(dp(12), dp(7), 0, dp(2))
                ViewCompat.setAccessibilityHeading(this, true)
            })
        }

        private fun divider() {
            body.addView(View(context).apply { setBackgroundColor(AeriUi.color(context, AeriUi.FIELD)) },
                LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { setMargins(dp(10), dp(2), dp(10), dp(2)) })
        }

        private fun percent(value: Int) = context.getString(R.string.aeri_reader_spacing_percent, value)

        private fun stepper(label: Int, minus: Int, plus: Int, value: () -> Int, range: IntRange,
            format: (Int) -> String, set: (Int) -> Unit) {
            val bar = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            val count = AeriUi.text(context, 16f).apply { gravity = Gravity.CENTER }
            lateinit var less: ImageButton
            lateinit var more: ImageButton
            fun refresh() {
                val v = value()
                count.text = format(v)
                count.contentDescription = context.getString(label) + ", " + count.text
                AeriUi.enable(less, v > range.first)
                AeriUi.enable(more, v < range.last)
            }
            fun adjust(amount: Int) { set(value() + amount); refresh(); changed() }
            less = AeriUi.button(context, AeriUi.Icon.MINUS, minus) { adjust(-1) }
            more = AeriUi.button(context, AeriUi.Icon.PLUS, plus) { adjust(1) }
            bar.addView(less, LinearLayout.LayoutParams(dp(48), dp(48)))
            bar.addView(count, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            bar.addView(more, LinearLayout.LayoutParams(dp(48), dp(48)))
            body.addView(bar)
            refresh()
        }
    }

    private fun dp(value: Int) = AeriUi.dp(context, value)
}

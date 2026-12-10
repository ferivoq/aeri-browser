// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import java.util.Locale
import kotlin.math.roundToInt

internal class AeriSiteAppearanceSheet(
    private val context: Activity,
    host: String,
    initial: AeriSiteAppearance,
    private val preview: (AeriSiteAppearance) -> Unit,
    private val save: (AeriSiteAppearance) -> Unit,
    onClose: () -> Unit,
) {
    private var draft = initial
    private var showingText = false
    private var tuningExpanded = false
    private var shownAccent: Int? = null
    private var renderedPalette = false
    private val livePreview = Runnable { preview(draft) }
    private val modal = AeriModalSheet(
        context, R.string.aeri_site_appearance_title,
        scrimOpacity = 0.08f, fitBelowStatusBar = true, onClose = onClose,
    )
    private val themeChoices = listOf(AeriSiteAppearance.Theme.ORIGINAL, AeriSiteAppearance.Theme.LIGHT,
        AeriSiteAppearance.Theme.DARK, AeriSiteAppearance.Theme.TINT).associateWith { theme ->
        val (paper, ink) = when (theme) {
            AeriSiteAppearance.Theme.ORIGINAL -> AeriUi.color(context, AeriUi.FIELD) to AeriUi.color(context, AeriUi.TEXT)
            AeriSiteAppearance.Theme.LIGHT -> 0xfff7f5ef.toInt() to 0xff343330.toInt()
            AeriSiteAppearance.Theme.DARK -> 0xff26262b.toInt() to Color.WHITE
            AeriSiteAppearance.Theme.TINT -> AeriUi.accent(context) to AeriUi.onAccent(context)
        }
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isFocusable = true
            setPadding(0, dp(8), 0, dp(8))
            contentDescription = context.getString(theme.label)
            setOnClickWithHaptic { update(draft.copy(theme = theme)) }
            addView(AeriUi.text(context, 16f).apply {
                setText(R.string.aeri_type_sample)
                typeface = Typeface.SERIF
                gravity = Gravity.CENTER
                setTextColor(ink)
                background = AeriUi.surface(context, paper, 7)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(35), dp(27)))
            addView(AeriUi.text(context, 13f).apply {
                setText(theme.label)
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, rowParams(top = 4))
        }
    }
    private val colors = listOf(
        null to R.string.aeri_site_color_aeri,
        0xff527bdb.toInt() to R.string.aeri_site_color_blue,
        0xff4e9a77.toInt() to R.string.aeri_site_color_green,
        0xffab79d0.toInt() to R.string.aeri_site_color_violet,
        0xffca7091.toInt() to R.string.aeri_site_color_rose,
        0xffc38957.toInt() to R.string.aeri_site_color_amber,
    )
    private val swatches: List<ImageButton> = colors.map { (color, label) ->
        AeriUi.button(context, AeriUi.Icon.CHECK, label) { update(draft.copy(accent = color)) }
    }
    private val hueValue = AeriUi.text(context, 13f, AeriUi.MUTED)
    private val hue: SeekBar = slider(R.string.aeri_site_color_hue, 359) {
        update(draft.copy(accent = Color.HSVToColor(floatArrayOf(it.toFloat(), .67f, .89f))))
    }.apply { progressDrawable = hueTrack() }
    private val strengthLabel = AeriUi.text(context, 13f, AeriUi.MUTED)
    private val strength: SeekBar = slider(R.string.aeri_site_tint_strength, 20) {
        update(draft.copy(strength = it * 5))
    }
    private val brightnessLabel = AeriUi.text(context, 13f, AeriUi.MUTED)
    private val brightness = slider(R.string.aeri_site_color_brightness, 20) {
        update(draft.copy(brightness = it * 5 - 50))
    }
    private val contrastLabel = AeriUi.text(context, 13f, AeriUi.MUTED)
    private val contrast = slider(R.string.aeri_site_color_contrast, 20) {
        update(draft.copy(contrast = it * 5 - 50))
    }
    private val saturationLabel = AeriUi.text(context, 13f, AeriUi.MUTED)
    private val saturation = slider(R.string.aeri_site_color_original_saturation, 20) {
        update(draft.copy(saturation = it * 5))
    }
    private val tintBases = AeriSiteAppearance.Base.entries.map { base ->
        val label = when (base) {
            AeriSiteAppearance.Base.ORIGINAL -> R.string.aeri_site_appearance_original
            AeriSiteAppearance.Base.LIGHT -> R.string.aeri_site_appearance_light
            AeriSiteAppearance.Base.DARK -> R.string.aeri_site_appearance_dark
        }
        action(label) { update(draft.copy(tintBase = base)) }.apply {
            contentDescription = context.getString(base.label)
        }
    }
    private val fontChoices: List<TextView> = AeriSiteAppearance.Font.entries.map { font ->
        val title = when (font) {
            AeriSiteAppearance.Font.SANS -> R.string.aeri_site_appearance_sans_short
            AeriSiteAppearance.Font.MONO -> R.string.aeri_site_appearance_mono_short
            else -> font.label
        }
        action(title) { update(draft.copy(font = font)) }.apply {
            contentDescription = context.getString(font.label)
            typeface = when (font) {
                AeriSiteAppearance.Font.ORIGINAL -> Typeface.DEFAULT
                AeriSiteAppearance.Font.SANS -> Typeface.SANS_SERIF
                AeriSiteAppearance.Font.SERIF -> Typeface.SERIF
                AeriSiteAppearance.Font.MONO -> Typeface.MONOSPACE
            }
        }
    }
    private val sizeLabel = AeriUi.text(context, 13f, AeriUi.MUTED)
    private val size: SeekBar = slider(R.string.aeri_site_text_size, 16) {
        update(draft.copy(textSize = 80 + it * 5))
    }
    private val reset: TextView = action(R.string.aeri_site_appearance_reset) {
        update(AeriSiteAppearance.DEFAULT)
    }.apply { setTextColor(AeriUi.accent(context)) }
    private val tuning = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(0, dp(8), 0, dp(4))
        addView(strengthLabel)
        addView(strength, rowParams(height = 44))
        addView(sectionTitle(R.string.aeri_site_color_base), rowParams(top = 6))
        addView(segments(tintBases), rowParams(top = 6))
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(sectionTitle(R.string.aeri_site_color_hue), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(hueValue, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, rowParams(top = 14))
        addView(hue, rowParams(height = 44))
        addView(brightnessLabel, rowParams(top = 4))
        addView(brightness, rowParams(height = 44))
        addView(contrastLabel, rowParams(top = 4))
        addView(contrast, rowParams(height = 44))
        addView(saturationLabel, rowParams(top = 4))
        addView(saturation, rowParams(height = 44))
    }
    private val tuningPanel = ExpandingSection(tuning)
    private val tuningButton = disclosure(R.string.aeri_site_color_adjust) {
        tuningExpanded = !tuningExpanded
        if (tuningExpanded) showingText = false
        render(animate = true)
    }
    private val tintPanel = ExpandingSection(LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(group().apply {
            addView(LinearLayout(context).apply {
                for (swatch in swatches) addView(swatch, LinearLayout.LayoutParams(0, dp(48), 1f))
            }, rowParams())
            addView(tuningButton, rowParams())
            addView(tuningPanel, rowParams())
        }, rowParams(top = 8))
    })
    private val typography = ExpandingSection(LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(dp(12), dp(2), dp(12), dp(8))
        addView(sectionTitle(R.string.aeri_reader_font))
        addView(segments(fontChoices), rowParams(top = 6))
        addView(sizeLabel, rowParams(top = 12))
        addView(size, rowParams(height = 44))
    })
    private val textButton = disclosure(R.string.aeri_site_appearance_text) {
        showingText = !showingText
        if (showingText) tuningExpanded = false
        render(animate = true)
    }

    init {
        modal.body.setPaddingRelative(dp(18), dp(16), dp(18), dp(12))
        modal.body.addView(AeriUi.text(context, 17f).apply {
            setText(R.string.aeri_site_appearance_title)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            ViewCompat.setAccessibilityHeading(this, true)
        }, rowParams())
        modal.body.addView(AeriUi.text(context, 13f, AeriUi.MUTED).apply {
            text = host
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, rowParams(top = 2))

        modal.body.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            for (choice in themeChoices.values) addView(choice, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
        }, rowParams(top = 12))
        modal.body.addView(tintPanel, rowParams())
        modal.body.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = AeriUi.surface(context, AeriUi.GROUP, 16)
            addView(textButton, rowParams())
            addView(typography, rowParams())
        }, rowParams(top = 8))

        val footer = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val cancel = action(R.string.aeri_cancel) { dismiss() }
            val apply = action(R.string.aeri_site_appearance_save) {
                save(draft)
                dismiss()
            }.apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(AeriUi.onPill(context))
                background = AeriUi.ripple(context, AeriUi.PILL, 24)
            }
            addView(reset, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(cancel, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(apply, LinearLayout.LayoutParams(0, dp(48), 1.4f).apply { marginStart = dp(8) })
        }
        modal.body.addView(footer, rowParams(top = 12))
        render()
    }

    fun show() = modal.show()
    fun syncStatusBarIcons() = modal.syncStatusBarIcons()

    fun dismiss(animate: Boolean = true) {
        modal.body.removeCallbacks(livePreview)
        modal.dismiss(animate)
    }

    private fun update(value: AeriSiteAppearance): Unit {
        if (value == draft) return
        val themeChanged = draft.theme != value.theme
        draft = value
        if (themeChanged) tuningExpanded = false
        render(animate = themeChanged)
        modal.body.removeCallbacks(livePreview)
        modal.body.postOnAnimation(livePreview)
    }

    private fun render(animate: Boolean = false) {
        typography.reveal(showingText, animate)
        updateDisclosure(textButton, showingText)
        themeChoices.forEach { (theme, choice) ->
            val selected = theme == draft.theme
            if (choice.isSelected != selected || choice.background == null) {
                choice.isSelected = selected
                choice.background = AeriUi.ripple(context, if (selected) AeriUi.PILL else AeriUi.GROUP, 16)
            }
        }
        val showTint = draft.theme == AeriSiteAppearance.Theme.TINT
        if (showTint) {
            val color = draft.accent ?: AeriUi.accent(context)
            hueValue.text = AeriSiteAppearance.hex(color).uppercase(Locale.ROOT)
            val hsv = FloatArray(3)
            Color.colorToHSV(color, hsv)
            hue.progress = hsv[0].roundToInt()
            hue.thumbTintList = ColorStateList.valueOf(color)
            if (!renderedPalette || shownAccent != draft.accent) updateSwatches()
            strength.progress = draft.strength / 5
            strengthLabel.text = percent(R.string.aeri_site_tint_strength, draft.strength)
            tintBases.forEachIndexed { index, choice -> select(choice, index == draft.tintBase.ordinal) }
            brightness.progress = (draft.brightness + 50) / 5
            brightnessLabel.text = percent(R.string.aeri_site_color_brightness, draft.brightness)
            contrast.progress = (draft.contrast + 50) / 5
            contrastLabel.text = percent(R.string.aeri_site_color_contrast, draft.contrast)
            saturation.progress = draft.saturation / 5
            saturationLabel.text = percent(R.string.aeri_site_color_original_saturation, draft.saturation)
        }
        fontChoices.forEachIndexed { index, choice -> select(choice, index == draft.font.ordinal) }
        size.progress = (draft.textSize - 80) / 5
        sizeLabel.text = percent(R.string.aeri_site_text_size, draft.textSize)
        reset.isEnabled = draft != AeriSiteAppearance.DEFAULT
        reset.alpha = if (reset.isEnabled) 1f else 0.5f
        tuningPanel.reveal(tuningExpanded, animate)
        updateDisclosure(tuningButton, tuningExpanded)
        tintPanel.reveal(showTint, animate)
    }

    private fun updateSwatches() {
        renderedPalette = true
        shownAccent = draft.accent
        swatches.forEachIndexed { index, button ->
            val color = colors[index].first ?: AeriUi.accent(context)
            val selected = draft.accent == colors[index].first
            button.isSelected = selected
            button.imageAlpha = if (selected) 255 else 0
            button.imageTintList = ColorStateList.valueOf(
                if (ColorUtils.calculateLuminance(color) > 0.35) Color.BLACK else Color.WHITE,
            )
            val circle = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                if (selected) setStroke(dp(2), AeriUi.color(context, AeriUi.TEXT))
            }
            button.background = LayerDrawable(arrayOf(circle)).apply {
                setLayerSize(0, dp(32), dp(32))
                setLayerGravity(0, Gravity.CENTER)
            }
            button.setPadding(0, 0, 0, 0)
        }
    }

    private fun hueTrack() = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            if (bounds.width() <= 0) return
            val colors = IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f % 360f, .67f, .89f)) }
            paint.shader = LinearGradient(bounds.left.toFloat(), 0f, bounds.right.toFloat(), 0f,
                colors, null, Shader.TileMode.CLAMP)
        }
        override fun draw(canvas: Canvas) {
            val half = dp(4).toFloat()
            canvas.drawRoundRect(bounds.left.toFloat(), bounds.exactCenterY() - half,
                bounds.right.toFloat(), bounds.exactCenterY() + half, half, half, paint)
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
        @Deprecated("Drawable opacity is ignored by Android.")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private fun percent(label: Int, value: Int) = context.getString(
        R.string.aeri_site_appearance_percent, context.getString(label), value,
    )

    private fun select(view: TextView, selected: Boolean) {
        if (view.isSelected == selected && view.background != null) return
        view.isSelected = selected
        view.background = AeriUi.ripple(context, if (selected) AeriUi.PILL else Color.TRANSPARENT, 12)
        view.setTextColor(if (selected) AeriUi.onPill(context) else AeriUi.color(context, AeriUi.MUTED))
    }

    private fun group() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(dp(12), dp(4), dp(12), dp(4))
        background = AeriUi.surface(context, AeriUi.GROUP, 16)
    }

    private fun sectionTitle(title: Int) = AeriUi.text(context, 13f, AeriUi.MUTED).apply {
        setText(title)
    }

    private fun segments(items: List<TextView>) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(3), dp(3), dp(3), dp(3))
        background = AeriUi.surface(context, AeriUi.FIELD, 16)
        for (item in items) addView(item, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun action(title: Int, onClick: () -> Unit): TextView = AeriUi.text(context, 14f).apply {
        setText(title)
        gravity = Gravity.CENTER
        maxLines = 2
        minHeight = dp(AeriUi.TARGET)
        setPaddingRelative(dp(4), dp(4), dp(4), dp(4))
        isFocusable = true
        setOnClickWithHaptic { onClick() }
    }

    private fun disclosure(title: Int, onClick: () -> Unit) = action(title, onClick).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPaddingRelative(dp(12), dp(4), dp(12), dp(4))
        background = AeriUi.ripple(context, Color.TRANSPARENT, 16)
        compoundDrawablePadding = dp(8)
        compoundDrawableTintList = ColorStateList.valueOf(AeriUi.color(context, AeriUi.MUTED))
    }

    private fun updateDisclosure(button: TextView, expanded: Boolean) {
        if (button.isSelected == expanded && button.compoundDrawablesRelative[2] != null) return
        button.isSelected = expanded
        val arrow = if (expanded) AeriUi.Icon.UP else AeriUi.Icon.DOWN
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, arrow.drawableId, 0)
    }

    /** Change the measured height so the bottom-anchored sheet moves with its contents. */
    private inner class ExpandingSection(private val content: View) : FrameLayout(this@AeriSiteAppearanceSheet.context) {
        private var expanded = false
        private var motion: ValueAnimator? = null

        init {
            visibility = View.GONE
            addView(content, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        fun reveal(show: Boolean, animate: Boolean) {
            if (expanded == show) return
            val wasExpanded = expanded
            expanded = show
            cancelMotion()
            val container = parent as? View
            val availableWidth = container?.let { it.width - it.paddingLeft - it.paddingRight } ?: 0
            if (!animate || availableWidth <= 0 || !ValueAnimator.areAnimatorsEnabled()) {
                settle()
                return
            }

            val startHeight = layoutParams.height.takeIf { it >= 0 } ?: if (wasExpanded) height else 0
            val startAlpha = if (startHeight == 0) 0f else content.alpha
            content.measure(
                MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            val endHeight = if (show) content.measuredHeight else 0
            val endAlpha = if (show) 1f else 0f
            setHeight(startHeight)
            content.alpha = startAlpha
            visibility = View.VISIBLE
            motion = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (show) 330L else 260L
                interpolator = AeriUi.sheetOpeningMotion()
                addUpdateListener {
                    val fraction = it.animatedValue as Float
                    setHeight((startHeight + (endHeight - startHeight) * fraction).roundToInt())
                    val alpha = startAlpha + (endAlpha - startAlpha) * fraction
                    content.alpha = alpha
                    content.translationY = -dp(8) * (1f - alpha)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        motion = null
                        settle()
                    }
                })
                start()
            }
        }

        private fun setHeight(height: Int) {
            if (layoutParams.height == height) return
            layoutParams = layoutParams.apply { this.height = height }
        }

        private fun settle() {
            visibility = if (expanded) View.VISIBLE else View.GONE
            setHeight(WRAP_CONTENT)
            content.alpha = 1f
            content.translationY = 0f
        }

        private fun cancelMotion() {
            motion?.removeAllListeners()
            motion?.cancel()
            motion = null
        }

        override fun onDetachedFromWindow() {
            cancelMotion()
            settle()
            super.onDetachedFromWindow()
        }
    }

    private fun slider(label: Int, steps: Int, changed: (Int) -> Unit): SeekBar = SeekBar(context).apply {
        contentDescription = context.getString(label)
        max = steps
        progressTintList = ColorStateList.valueOf(AeriUi.accent(context))
        thumbTintList = progressTintList
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) changed(progress)
            }
        })
    }

    private fun rowParams(top: Int = 0, height: Int = WRAP_CONTENT) =
        LinearLayout.LayoutParams(MATCH_PARENT, if (height == WRAP_CONTENT) height else dp(height)).apply {
            topMargin = dp(top)
        }

    private fun dp(value: Int) = AeriUi.dp(context, value)
}

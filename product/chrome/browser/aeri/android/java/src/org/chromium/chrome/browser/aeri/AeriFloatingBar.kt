// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.chromium.chrome.browser.aeri.AeriPreferences.BarVisibility
import org.chromium.content_public.browser.RenderCoordinates
import org.chromium.content_public.browser.WebContents
import kotlin.math.abs
import kotlin.math.roundToInt

/** Keeps the address and controls above the document without changing its viewport as they move. */
internal class AeriFloatingBar(
    private val activity: Activity,
    private val row: FrameLayout,
    private val tabs: View,
    private val add: View,
    private val info: View,
    editAddress: () -> Unit,
) {
    private val barHeight = dp(70)
    private val buttonSize = dp(AeriUi.TARGET)
    private val sideMargin = dp(14)
    private val buttonGap = dp(8)
    private val addressInset = sideMargin + buttonSize + buttonGap
    private val scrollDistance = dp(44).toFloat()
    private val pillTriggerDistance = dp(20).toFloat()
    private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
    private val touchLocation = IntArray(2)
    private val detailViews = listOf(tabs, add, info)
    private val stage = object : FrameLayout(activity) {
        init { id = R.id.aeri_floating_bar }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean =
            !sheetOpen && super.dispatchTouchEvent(event)
    }
    private val scrim = View(activity).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val siteIcon = ImageView(activity).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val label = AeriUi.text(activity, 16f).apply {
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
    }
    private val address = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        setOnClickWithHaptic { editAddress() }
        addView(siteIcon, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(9) })
        addView(label, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
    }
    private val chip = FrameLayout(activity).apply {
        addView(address, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }
    val addressSurface: View get() = chip
    private val addressLayer = object : FrameLayout(activity) {
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            placeChip()
        }
    }.apply { addView(chip) }
    private var favicon: Bitmap? = null
    private var shown = false
    private var sheetOpen = false
    private var imeVisible = false
    private var behavior = BarVisibility.FIXED
    private var progress = 0f
    private var animation: ValueAnimator? = null
    private var pillTarget = 0f
    private var pillDragDistance = 0f
    private val sheetSlide = AeriBarSlide(::renderSheetProgress)
    private var revealAfterIme = false
    private var pillInset = 0
    private var contents: WebContents? = null
    private var privateMode = false
    private var trackingTouch = false
    private var dragging = false
    private var startX = 0f
    private var startY = 0f
    private var lastTouchY = 0f
    private var startProgress = 0f

    init {
        stage.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        stage.visibility = View.INVISIBLE
    }

    fun attach() {
        (row.parent as? ViewGroup)?.removeView(row)
        (info.parent as? ViewGroup)?.removeView(info)
        stage.addView(row, FrameLayout.LayoutParams(MATCH_PARENT, barHeight, Gravity.BOTTOM))
        // Leave the address layer below the two round buttons when they are expanded.
        row.addView(addressLayer, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        chip.addView(info, FrameLayout.LayoutParams(dp(40), MATCH_PARENT, Gravity.END))
        tabs.layoutParams = sideButton(Gravity.START)
        add.layoutParams = sideButton(Gravity.END)
        tabs.background = AeriUi.ripple(activity, AeriUi.GROUP, 24)
        val decor = activity.window.decorView as ViewGroup
        decor.addView(stage, FrameLayout.LayoutParams(MATCH_PARENT, barHeight, Gravity.BOTTOM))
        ViewCompat.setOnApplyWindowInsetsListener(stage) { _, insets ->
            placeStage(insets)
            insets
        }
        ViewCompat.getRootWindowInsets(decor)?.let(::placeStage)
        ViewCompat.requestApplyInsets(stage)
        applyAppearance()
        reset()
    }

    fun detach() {
        observe(null, BarVisibility.FIXED)
        show(false)
        (stage.parent as? ViewGroup)?.removeView(stage)
        stage.removeView(row)
        row.removeView(addressLayer)
        chip.removeView(info)
        ViewCompat.setOnApplyWindowInsetsListener(stage, null)
        listOf(tabs, add, info, row).forEach {
            it.alpha = 1f
            it.scaleX = 1f
            it.scaleY = 1f
            it.translationX = 0f
            it.translationY = 0f
            it.visibility = View.VISIBLE
        }
    }

    fun applyAppearance() {
        val color = if (privateMode) AeriUi.barSurface(activity, true)
            else AeriUi.color(activity, AeriUi.PRIVATE_SURFACE)
        scrim.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(ColorUtils.setAlphaComponent(color, 0), ColorUtils.setAlphaComponent(color, 205)))
        chip.background = LayerDrawable(arrayOf(AeriUi.surface(activity, AeriUi.barSurface(activity, privateMode), 29)))
        address.background = LayerDrawable(arrayOf(AeriUi.ripple(activity, Color.TRANSPARENT, 27)))
        applyPillInset()
        label.setTextColor(AeriUi.color(activity, AeriUi.TEXT))
        renderIcon()
    }

    fun setPrivateMode(value: Boolean) {
        if (privateMode == value) return
        privateMode = value
        applyAppearance()
    }

    fun setPage(host: String, icon: Bitmap?) {
        if (label.text != host) {
            label.text = host
            address.contentDescription = activity.getString(R.string.aeri_bar_edit_address, host)
            placeChip()
        }
        if (favicon !== icon) {
            favicon = icon
            renderIcon()
        }
    }

    @SuppressLint("UseKtx") // The Chromium target exposes AndroidX Core without its KTX helpers.
    fun capture(): AeriPageCapture.Frame? {
        if (!stage.isShown || stage.width <= 0 || stage.height <= 0) return null
        val bitmap = Bitmap.createBitmap(stage.width, stage.height, Bitmap.Config.ARGB_8888).apply {
            density = Bitmap.DENSITY_NONE
        }
        stage.draw(Canvas(bitmap))
        val origin = IntArray(2)
        stage.getLocationOnScreen(origin)
        return AeriPageCapture.Frame(bitmap, Rect(
            origin[0], origin[1], origin[0] + bitmap.width, origin[1] + bitmap.height,
        ))
    }

    fun show(visible: Boolean, coveredBySheet: Boolean = false, animateCover: Boolean = true) {
        val sheetChanged = sheetOpen != coveredBySheet
        val animate = shown && visible && animateCover
        shown = visible
        sheetOpen = coveredBySheet
        stage.importantForAccessibility = if (coveredBySheet) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        if (sheetChanged || !visible || !animateCover) {
            revealAfterIme = animate && !coveredBySheet && imeVisible
            if (revealAfterIme) sheetSlide.move(covered = true, animate = false)
            else sheetSlide.move(coveredBySheet, animate)
        }
        updateVisibility()
    }

    private fun renderSheetProgress(value: Float) {
        stage.translationY = maxOf(stage.height, barHeight) * value
        updateVisibility()
    }

    fun observe(webContents: WebContents?, visibility: BarVisibility) {
        val target = webContents?.takeIf { visibility != BarVisibility.FIXED && !it.isDestroyed }
        if (contents === target && behavior == visibility) return
        contents = target
        behavior = visibility
        reset()
    }

    fun reset() {
        animation?.cancel()
        animation = null
        trackingTouch = false
        dragging = false
        progress = 0f
        pillTarget = 0f
        renderProgress()
    }

    fun revealForNewTab() {
        if (!shown || sheetOpen || imeVisible) return
        when (behavior) {
            BarVisibility.ADDRESS_PILL -> animatePillTo(0f)
            BarVisibility.HIDDEN -> if (progress > 0f) animateProgressTo(0f, 380L)
            BarVisibility.FIXED -> Unit
        }
    }

    fun onPageTouch(event: MotionEvent, viewport: () -> Rect?) {
        if (!shown || sheetOpen || imeVisible || contents == null) return
        val x = event.rawX
        val y = event.rawY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val bounds = viewport() ?: return
                trackingTouch = bounds.contains(x.toInt(), y.toInt()) &&
                    !hit(chip, x, y) && !hit(tabs, x, y) && !hit(add, x, y)
                dragging = false
                startX = x
                startY = y
                lastTouchY = y
                startProgress = if (behavior == BarVisibility.ADDRESS_PILL) pillTarget else progress
                pillDragDistance = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                if (!trackingTouch) return
                if (!dragging) {
                    val travel = abs(y - startY)
                    if (travel <= touchSlop || travel <= abs(x - startX)) return
                    val coordinates = contents?.let(RenderCoordinates::fromWebContents) ?: return
                    if (coordinates.maxVerticalScrollPixInt <= 0) return
                    if (y > startY && coordinates.scrollYPixInt <= 0 && progress == 0f) return
                    if (y < startY &&
                        coordinates.scrollYPixInt >= coordinates.maxVerticalScrollPixInt && progress == 0f) return
                    if (behavior == BarVisibility.HIDDEN) {
                        animation?.cancel()
                        animation = null
                    }
                    dragging = true
                }
                val change = lastTouchY - y
                lastTouchY = y
                if (behavior == BarVisibility.ADDRESS_PILL) {
                    updatePillTarget(change)
                } else {
                    setProgress(progress + change / scrollDistance)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging && behavior == BarVisibility.HIDDEN) {
                    animateProgressTo(if (progress >= 0.5f) 1f else 0f, 220L)
                }
                trackingTouch = false
                dragging = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (dragging) {
                    if (behavior == BarVisibility.ADDRESS_PILL) animatePillTo(startProgress)
                    else setProgress(startProgress)
                }
                trackingTouch = false
                dragging = false
            }
        }
    }

    private fun hit(view: View, x: Float, y: Float): Boolean {
        if (!view.isShown) return false
        view.getLocationOnScreen(touchLocation)
        val left = touchLocation[0]
        val top = touchLocation[1]
        return x >= left && x < left + view.width && y >= top && y < top + view.height
    }

    private fun updatePillTarget(change: Float) {
        // Once the reading direction is clear, finish the morph at a steady pace even on a fling.
        pillDragDistance = (pillDragDistance + change).coerceIn(-pillTriggerDistance, pillTriggerDistance)
        if (pillDragDistance >= pillTriggerDistance) animatePillTo(1f)
        else if (pillDragDistance <= -pillTriggerDistance) animatePillTo(0f)
    }

    private fun animatePillTo(target: Float) {
        if (target == pillTarget) return
        pillTarget = target
        animateProgressTo(target, 380L)
    }

    private fun animateProgressTo(target: Float, durationMs: Long) {
        animation?.cancel()
        animation = null
        if (!ValueAnimator.areAnimatorsEnabled() || target == progress) {
            setProgress(target)
            return
        }
        animation = ValueAnimator.ofFloat(progress, target).apply {
            duration = durationMs
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { setProgress(it.animatedValue as Float) }
            start()
        }
    }

    private fun setProgress(value: Float) {
        val next = value.coerceIn(0f, 1f)
        if (next == progress) return
        progress = next
        renderProgress()
    }

    private fun renderProgress() {
        val hide = behavior == BarVisibility.HIDDEN
        val full = 1f - progress
        row.alpha = if (hide) full else 1f
        row.translationY = if (hide) dp(22) * progress else 0f
        scrim.alpha = if (hide) full else 1f - progress * 0.35f
        val detailAlpha = if (hide) 1f else (1f - progress * 1.65f).coerceAtLeast(0f)
        val rtl = if (row.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
        tabs.translationX = if (hide) 0f else dp(13) * progress * rtl
        add.translationX = -tabs.translationX
        detailViews.forEach {
            it.alpha = detailAlpha
            it.scaleX = if (hide) 1f else 1f - 0.16f * progress
            it.scaleY = it.scaleX
            val visibility = if (detailAlpha == 0f) View.INVISIBLE else View.VISIBLE
            if (it.visibility != visibility) it.visibility = visibility
        }
        placeChip()
        updateVisibility()
    }

    private fun placeChip() {
        val width = addressLayer.width
        val height = addressLayer.height
        if (width <= 0 || height <= 0) return
        val expanded = (width - addressInset * 2).coerceAtLeast(1)
        val collapse = if (behavior == BarVisibility.ADDRESS_PILL) progress else 0f
        val labelSize = 16f - 2f * collapse
        label.textSize = labelSize
        val compact = (label.paint.measureText(label.text.toString()) * (14f / labelSize))
            .roundToInt().plus(dp(41)).coerceIn(minOf(dp(76), expanded), minOf(dp(148), expanded))
        val chipWidth = (expanded - (expanded - compact) * collapse).roundToInt()
        val chipHeight = (dp(52) - dp(4) * collapse).roundToInt()
        val iconSize = (dp(18) - dp(3) * collapse).roundToInt()
        val iconGap = (dp(9) - dp(3) * collapse).roundToInt()
        val iconParams = siteIcon.layoutParams as LinearLayout.LayoutParams
        if (iconParams.width != iconSize || iconParams.marginEnd != iconGap) {
            iconParams.width = iconSize
            iconParams.height = iconSize
            iconParams.marginEnd = iconGap
            siteIcon.layoutParams = iconParams
        }
        val start = (dp(13) - dp(3) * collapse).roundToInt()
        val end = dp(10) + (dp(39) * (1f - collapse)).roundToInt()
        if (address.paddingStart != start || address.paddingEnd != end) {
            address.setPaddingRelative(start, 0, end, 0)
        }
        val inset = (dp(6) * collapse).roundToInt()
        if (inset != pillInset) {
            pillInset = inset
            applyPillInset()
        }
        val left = (width - chipWidth) / 2
        val top = (height - chipHeight) / 2 + (dp(6) * collapse).roundToInt()
        chip.measure(MeasureSpec.makeMeasureSpec(chipWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(chipHeight, MeasureSpec.EXACTLY))
        chip.layout(left, top, left + chipWidth, top + chipHeight)
    }

    private fun applyPillInset() {
        (chip.background as? LayerDrawable)?.setLayerInset(0, 0, pillInset, 0, pillInset)
        (address.background as? LayerDrawable)?.setLayerInset(0, 0, pillInset, 0, pillInset)
        chip.invalidate()
        address.invalidate()
    }

    private fun placeStage(insets: WindowInsetsCompat) {
        val navigation = WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout()
        val safe = insets.getInsetsIgnoringVisibility(navigation)
        var bottom = safe.bottom
        var left = safe.left
        var right = safe.right
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = activity.windowManager.currentWindowMetrics
            val windowInsets = WindowInsetsCompat.toWindowInsetsCompat(metrics.windowInsets)
            val windowSafe = windowInsets.getInsetsIgnoringVisibility(navigation)
            val decor = activity.window.decorView
            val origin = IntArray(2)
            decor.getLocationOnScreen(origin)
            val decorBottom = origin[1] + decor.height
            bottom = maxOf(bottom, decorBottom - (metrics.bounds.bottom - windowSafe.bottom))
            left = maxOf(left, windowSafe.left)
            right = maxOf(right, windowSafe.right)
        }
        val rowParams = row.layoutParams as FrameLayout.LayoutParams
        if (rowParams.bottomMargin != bottom) {
            rowParams.bottomMargin = bottom
            row.layoutParams = rowParams
            // The fade reaches the window edge while the touch targets stay clear of the nav bar.
            val stageParams = stage.layoutParams
            stageParams.height = barHeight + bottom
            stage.layoutParams = stageParams
        }
        if (row.paddingLeft != left || row.paddingRight != right) {
            row.setPadding(left, 0, right, 0)
        }
        imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
        if (revealAfterIme && !imeVisible) {
            revealAfterIme = false
            sheetSlide.move(covered = false, animate = true)
        }
        updateVisibility()
    }

    private fun updateVisibility() {
        val visible = shown && (!imeVisible || sheetOpen) && sheetSlide.progress < 1f &&
            (behavior != BarVisibility.HIDDEN || progress < 1f)
        val visibility = if (visible) View.VISIBLE else View.INVISIBLE
        if (stage.visibility != visibility) stage.visibility = visibility
    }

    private fun renderIcon() {
        val image = favicon
        if (privateMode) siteIcon.setImageDrawable(AeriUi.icon(activity, AeriUi.Icon.EYES_FILLED, 18))
        else if (image != null) siteIcon.setImageBitmap(image)
        else siteIcon.setImageDrawable(AeriUi.icon(activity, AeriUi.Icon.GLOBE, 18))
    }

    private fun sideButton(gravity: Int) =
        FrameLayout.LayoutParams(buttonSize, buttonSize, gravity or Gravity.CENTER_VERTICAL).apply {
            if (gravity == Gravity.START) marginStart = sideMargin else marginEnd = sideMargin
        }

    private fun dp(size: Int) = AeriUi.dp(activity, size)
}

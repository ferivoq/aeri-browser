// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Path
import android.transition.ChangeBounds
import android.transition.TransitionManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import kotlin.math.abs

internal enum class SpaceStyle(val icon: AeriUi.Icon, val label: Int, val ink: Int) {
    HOME(AeriUi.Icon.HOME, R.string.aeri_space_home, 0xffff8398.toInt()),
    WORK(AeriUi.Icon.BRIEFCASE, R.string.aeri_space_work, 0xffa99cff.toInt()),
    TRAVEL(AeriUi.Icon.FLIGHT, R.string.aeri_space_travel, 0xff68daef.toInt()),
    MUSIC(AeriUi.Icon.MUSIC, R.string.aeri_space_music, 0xffff92d2.toInt()),
    STUDY(AeriUi.Icon.SCHOOL, R.string.aeri_space_study, 0xff8ad9ad.toInt()),
    EXPLORE(AeriUi.Icon.GLOBE, R.string.aeri_space_explore, 0xffffbe80.toInt()),
    FOOD(AeriUi.Icon.FOOD, R.string.aeri_space_food, 0xffeabe8f.toInt()),
    GAMES(AeriUi.Icon.GAMES, R.string.aeri_space_games, 0xffb6a4ef.toInt()),
    FILM(AeriUi.Icon.FILM, R.string.aeri_space_film, 0xff79cbd6.toInt()),
    PETS(AeriUi.Icon.PETS, R.string.aeri_space_pets, 0xffdfb197.toInt()),
    SHOPPING(AeriUi.Icon.SHOPPING, R.string.aeri_space_shopping, 0xffed9eb2.toInt()),
    CODE(AeriUi.Icon.CODE, R.string.aeri_space_code, 0xff85ceac.toInt()),
    READING(AeriUi.Icon.READER, R.string.aeri_space_reading, 0xffa8bdf5.toInt()),
    PHOTOS(AeriUi.Icon.IMAGE, R.string.aeri_space_photos, 0xffedb4cf.toInt()),
    PRIVACY(AeriUi.Icon.SHIELD, R.string.aeri_space_privacy, 0xff8dcdd0.toInt()),
    IDEAS(AeriUi.Icon.SPARKLE, R.string.aeri_space_ideas, 0xffe6c27f.toInt());

    companion object {
        fun of(entry: AeriBookmarks.Entry): SpaceStyle = entries.find { it.name == entry.style }
            ?: if (entry.id == AeriBookmarks.HOME_ID) HOME
                else entries[1 + Math.floorMod(entry.id.hashCode(), EXPLORE.ordinal)]
    }
}

/** A single horizontal movement drives the panel, the page crop and the underlying tab carousel. */
internal class AeriSpaceDrawer(
    context: Context,
    private val panel: View,
    private val fromLivePage: Boolean,
    openPreview: () -> Unit,
    private val canDrag: () -> Boolean,
    private val onProgress: (Float, Boolean) -> Unit,
    private val onClosed: () -> Unit,
) : FrameLayout(context) {
    private val easing = PathInterpolator(0.25f, 0.06f, 0.18f, 1f)
    private var animator: ValueAnimator? = null
    private var position = 0f
    private var edge = 0
    private var hasPage = fromLivePage
    private val sign get() = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1 else 1
    private var downX = 0f
    private var downY = 0f
    private var dragStart = 0f
    private var dragging = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val field = View(context).apply { setBackgroundColor(AeriUi.color(context, AeriUi.SURFACE)) }
    private val frameGap = AeriUi.dp(context, 8)
    private var frameTop = frameGap
    private var frameBottom = frameGap
    private val sheetPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val pageClip = Rect()
    private val previewPath = Path()
    private val imageBounds = RectF()
    private var bitmap: Bitmap? = null
    private var outgoingPreview: Bitmap? = null
    private var previewShift = 0f
    private var previewAnimator: ValueAnimator? = null
    private var exitToLive = false
    private var linkOrigin: Rect? = null
    private val revealRect = RectF()
    private val revealPath = Path()
    private val page = object : View(context) {
        @SuppressLint("UseKtx") // Chromium provides AndroidX Core without its Canvas KTX helpers.
        override fun onDraw(canvas: Canvas) {
            if (position <= 0f) return
            if (previewShift == 0f) {
                drawPage(canvas, bitmap)
                return
            }
            val saved = canvas.save()
            if (sign > 0) canvas.clipRect(0, 0, edge, height) else canvas.clipRect(width - edge, 0, width, height)
            val direction = if (previewShift > 0f) 1 else -1
            canvas.translate(previewShift - direction * edge, 0f)
            drawPage(canvas, outgoingPreview)
            canvas.translate(direction * edge.toFloat(), 0f)
            drawPage(canvas, bitmap)
            canvas.restoreToCount(saved)
        }

        @SuppressLint("UseKtx")
        private fun drawPage(canvas: Canvas, image: Bitmap?) {
            if (image == null) return
            val position = if (linkOrigin != null) 1f else this@AeriSpaceDrawer.position
            val start = source
            val rtl = sign < 0
            val outer = AeriUi.dp(context, 28).toFloat()
            val endLeft = if (rtl) width - edge.toFloat() else -outer
            val endRight = if (rtl) width + outer else edge.toFloat()
            val startLeft = start?.left?.toFloat() ?: 0f
            val startRight = start?.right?.toFloat() ?: width.toFloat()
            val startTop = start?.top?.toFloat() ?: frameTop.toFloat()
            val endBottom = (height - frameBottom).coerceAtLeast(frameTop).toFloat()
            val startBottom = start?.bottom?.toFloat() ?: endBottom
            rect.set(startLeft + (endLeft - startLeft) * position, startTop + (frameTop - startTop) * position,
                startRight + (endRight - startRight) * position, startBottom + (endBottom - startBottom) * position)
            if (start == null && !fromLivePage && !exitToLive) {
                // An off-screen tab has no card to morph. Bring its peek in with the drawer.
                rect.set(endLeft, frameTop.toFloat(), endRight, endBottom)
                rect.offset(sign * (width - edge) * (1f - position), 0f)
            }
            val startRadius = if (fromLivePage || exitToLive) 0 else 20
            val radius = AeriUi.dp(context, startRadius) + position * AeriUi.dp(context, 30 - startRadius)
            val scale = maxOf(rect.width() / image.width, rect.height() / image.height)
            val w = image.width * scale
            val h = image.height * scale
            val anchor = .5f + (if (rtl) .40f else -.40f) * position
            val left = rect.left - (w - rect.width()) * anchor
            val top = rect.top - (h - rect.height()) * .5f
            imageBounds.set(left, top, left + w, top + h)
            previewPath.rewind()
            previewPath.addRoundRect(rect, radius, radius, Path.Direction.CW)
            val save = canvas.save()
            canvas.clipPath(previewPath)
            canvas.drawBitmap(image, null, imageBounds, sheetPaint)
            canvas.restoreToCount(save)
            shade.color = Color.argb((64 * position).toInt(), 0, 0, 0)
            canvas.drawRoundRect(rect, radius, radius, shade)
        }
    }
    private val peekButton = View(context).apply {
        contentDescription = context.getString(R.string.aeri_close_spaces)
        isFocusable = true
        setOnClickWithHaptic { openPreview() }
    }
    var source: Rect? = null // Same edge-to-edge window coordinates as the tab card.
    var rail: View? = null
    private var draggable = false
    init {
        isClickable = true
        panel.setBackgroundColor(AeriUi.color(context, AeriUi.SURFACE))
        addView(field, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(page, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(peekButton, LayoutParams(0, MATCH_PARENT, Gravity.START))
        addView(panel, LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.END))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        edge = if (hasPage) (width * .19f).toInt().coerceAtMost(AeriUi.dp(context, 108)) else 0
        (panel.layoutParams as LayoutParams).apply {
            leftMargin = if (sign > 0) edge else 0
            rightMargin = if (sign < 0) edge else 0
        }
        (peekButton.layoutParams as LayoutParams).apply {
            this.width = edge
            topMargin = frameTop
            bottomMargin = frameBottom
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val safeTop = frameTop - frameGap
        pageClip.set(0, safeTop, width, (height - frameBottom + frameGap).coerceAtLeast(safeTop))
        page.clipBounds = pageClip
        seek(position)
    }

    fun setHasPage(available: Boolean, opensTab: Boolean) {
        peekButton.contentDescription = context.getString(
            if (opensTab) R.string.aeri_bookmark_open_current_tab else R.string.aeri_close_spaces,
        )
        peekButton.visibility = if (available) VISIBLE else GONE
        if (hasPage == available) return
        if (isLaidOut && position == 1f && ValueAnimator.areAnimatorsEnabled()) {
            TransitionManager.beginDelayedTransition(this, ChangeBounds().apply {
                addTarget(panel)
                duration = 270
                interpolator = easing
            })
        }
        hasPage = available
        if (!available) finishPreviewSwitch()
        requestLayout()
    }

    fun setBitmap(image: Bitmap?) {
        if (bitmap === image) return
        bitmap = image
        seek(position)
    }

    fun switchPreview(direction: Int) {
        finishPreviewSwitch()
        if (position < .99f || edge == 0 || !ValueAnimator.areAnimatorsEnabled()) return
        outgoingPreview = bitmap
        val start = direction * sign * edge.toFloat()
        previewShift = start
        previewAnimator = ValueAnimator.ofFloat(start, 0f).apply {
            duration = 370
            interpolator = easing
            addUpdateListener { previewShift = it.animatedValue as Float; page.invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { outgoingPreview = null }
            })
            start()
        }
    }

    private fun finishPreviewSwitch() {
        previewAnimator?.cancel()
        previewAnimator = null
        outgoingPreview = null
        previewShift = 0f
    }

    fun exitToPage(rowBounds: Rect?) {
        exitToLive = true
        if (rowBounds != null) {
            val location = IntArray(2)
            getLocationOnScreen(location)
            linkOrigin = Rect(rowBounds).apply { offset(-location[0], -location[1]) }
        }
        settle(false)
    }

    fun setSystemInsets(top: Int, bottom: Int) {
        if (frameTop == top + frameGap && frameBottom == bottom + frameGap) return
        frameTop = top + frameGap
        frameBottom = bottom + frameGap
        requestLayout()
    }

    private fun seek(fraction: Float) {
        position = fraction.coerceIn(0f, 1f)
        val offset = sign * (1f - position)
        field.translationX = if (linkOrigin != null) 0f else width * offset
        panel.translationX = if (linkOrigin != null) AeriUi.dp(context, 28) * offset else (width - edge) * offset
        if (linkOrigin != null) invalidate()
        onProgress(position, bitmap != null && source != null)
        page.invalidate()
    }

    @SuppressLint("UseKtx")
    override fun dispatchDraw(canvas: Canvas) {
        val origin = linkOrigin
        if (origin == null || position >= 1f) {
            super.dispatchDraw(canvas)
            return
        }
        // Reveal the actual destination through the expanding row, including its live bottom bar.
        revealRect.set(origin.left * position, origin.top * position,
            width + (origin.right - width) * position, height + (origin.bottom - height) * position)
        val radius = AeriUi.dp(context, AeriUi.PAGE_INFO_RADIUS) * position
        revealPath.rewind()
        revealPath.addRoundRect(revealRect, radius, radius, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipOutPath(revealPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    fun dragOpen(distance: Float) {
        stop()
        seek(distance / (measuredWidth - edge).coerceAtLeast(1))
    }

    fun settle(open: Boolean) {
        stop()
        val end = if (open) 1f else 0f
        if (!ValueAnimator.areAnimatorsEnabled() || abs(end - position) < .001f) {
            seek(end)
            if (!open) onClosed()
            return
        }
        animator = ValueAnimator.ofFloat(position, end).apply {
            duration = (440 * abs(end - position)).toLong().coerceAtLeast(110)
            interpolator = easing
            addUpdateListener { seek(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    animator = null
                    if (!open) onClosed()
                }
            })
            start()
        }
    }

    fun stop() {
        finishPreviewSwitch()
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
    }

    fun backProgress(progress: Float) {
        stop()
        seek(1f - progress)
    }

    private fun startDrag(event: MotionEvent): Boolean {
        val dx = (event.x - downX) * sign
        if (!draggable || dx <= slop || dx <= abs(event.y - downY) * 1.35f) return false
        stop()
        dragStart = position
        dragging = true
        return true
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
                val bar = rail
                val pos = IntArray(2)
                bar?.getLocationOnScreen(pos)
                draggable = canDrag() && (bar == null || !bar.isShown ||
                    event.rawY !in pos[1].toFloat()..(pos[1] + bar.height).toFloat())
            }
            MotionEvent.ACTION_MOVE -> return startDrag(event)
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility") // The page-edge button and system Back also close the drawer.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // The unused area of an empty pane can give the drawer the DOWN directly.
        if (!dragging && !(event.actionMasked == MotionEvent.ACTION_MOVE && startDrag(event))) {
            return super.onTouchEvent(event)
        }
        val dx = (event.x - downX) * sign
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> seek(dragStart - dx / (width - edge).coerceAtLeast(1))
            MotionEvent.ACTION_CANCEL -> settle(true)
            MotionEvent.ACTION_UP -> {
                val velocity = dx / (event.eventTime - event.downTime).coerceAtLeast(1)
                settle(position > .65f && !(dx > slop * 2 && velocity > width * .0008f))
            }
        }
        return true
    }
}

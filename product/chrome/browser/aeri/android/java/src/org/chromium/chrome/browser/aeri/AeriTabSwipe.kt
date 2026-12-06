// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import kotlin.math.abs

/** An adjacent tab slides over the live page and expands when the drag commits. */
internal class AeriTabSwipe(
    private val activity: Activity,
    context: Context,
    private val viewport: () -> Rect?,
    private val onDragStart: () -> Unit,
    private val destination: (Int) -> Page?,
    private val preview: (Int) -> Bitmap?,
    private val select: (Int, Runnable) -> Boolean,
) {
    data class Page(val id: Int, val color: Int, val favicon: Bitmap?)

    private companion object {
        const val PREVIEW_SCALE = 0.94f
        const val EXPANSION_START = 0.45f
    }

    var acceptEmptySpace = true

    val bar: FrameLayout = object : FrameLayout(context) {
        override fun onInterceptTouchEvent(event: MotionEvent): Boolean = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                begin(event)
                false
            }
            MotionEvent.ACTION_MOVE -> claim(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                releaseTracker()
                false
            }
            else -> false
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> return acceptEmptySpace
                MotionEvent.ACTION_MOVE -> if (dragging) update(event) else claim(event)
                MotionEvent.ACTION_UP -> {
                    if (dragging) finish(event, canceled = false)
                    else {
                        releaseTracker()
                        performClick()
                    }
                }
                MotionEvent.ACTION_CANCEL -> finish(event, canceled = true)
                MotionEvent.ACTION_POINTER_DOWN -> if (dragging) finish(event, canceled = true)
            }
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val flingSpeed = AeriUi.dp(context, 650)
    private val cornerRadius = AeriUi.dp(context, 20).toFloat()
    private val overlay = activity.window.decorView as ViewGroup
    private val reveal = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val bounds = RectF()
        private val iconBounds = RectF()
        private val imageMatrix = Matrix()
        private var thumbnail: Bitmap? = null
        private var thumbnailShader: BitmapShader? = null

        @SuppressLint("UseKtx") // The Chromium target exposes AndroidX Core without its KTX helpers.
        override fun onDraw(canvas: Canvas) {
            val page = target ?: return
            val inset = (1f - PREVIEW_SCALE) * (1f - expansion) / 2f
            val travel = dragDistance(width) * direction * (1f - progress)
            bounds.set(width * inset - travel, height * inset,
                width * (1f - inset) - travel, height * (1f - inset))
            val saved = canvas.save()
            canvas.clipRect(0, 0, width, height)
            drawPage(canvas, page, handoffPreview ?: preview(page.id))
            canvas.restoreToCount(saved)
        }

        private fun drawPage(canvas: Canvas, page: Page, bitmap: Bitmap?) {
            if (bitmap !== thumbnail) {
                thumbnail = bitmap
                thumbnailShader = bitmap?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            }
            paint.color = page.color
            if (bitmap != null) {
                val scale = maxOf(bounds.width() / bitmap.width, bounds.height() / bitmap.height)
                imageMatrix.setScale(scale, scale)
                imageMatrix.postTranslate(bounds.centerX() - bitmap.width * scale / 2,
                    bounds.centerY() - bitmap.height * scale / 2)
                thumbnailShader?.setLocalMatrix(imageMatrix)
                paint.shader = thumbnailShader
            }
            val radius = cornerRadius * (1f - expansion)
            canvas.drawRoundRect(bounds, radius, radius, paint)
            paint.shader = null
            if (bitmap == null) {
                page.favicon?.let {
                    val size = cornerRadius
                    iconBounds.set(bounds.centerX() - size, bounds.centerY() - size,
                        bounds.centerX() + size, bounds.centerY() + size)
                    canvas.drawBitmap(it, null, iconBounds, paint)
                }
            }
        }

        fun clearThumbnail() {
            thumbnail = null
            thumbnailShader = null
        }
    }

    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var tracker: VelocityTracker? = null
    private var dragging = false
    private var blocked = false
    private var overlayAttached = false
    private var progress = 0f
    private var expansion = 0f
    private var direction = 1
    private var previous: Page? = null
    private var next: Page? = null
    private var target: Page? = null
    private var handoffPreview: Bitmap? = null
    private var animator: ValueAnimator? = null
    private var settling = false

    private fun begin(event: MotionEvent) {
        releaseTracker()
        blocked = settling
        if (blocked) return
        pointer = event.getPointerId(0)
        downX = event.x
        downY = event.y
        tracker = VelocityTracker.obtain().apply { addMovement(event) }
    }

    private fun claim(event: MotionEvent): Boolean {
        if (blocked || pointer == MotionEvent.INVALID_POINTER_ID || event.pointerCount != 1) return false
        val dx = event.x - downX
        val dy = event.y - downY
        if (abs(dy) > slop && abs(dy) > abs(dx)) blocked = true
        if (blocked || abs(dx) <= slop || abs(dx) < abs(dy) * 1.25f) return false
        previous = destination(-1)
        next = destination(1)
        blocked = previous == null && next == null
        if (blocked) return false
        val bounds = viewport() ?: return false
        val origin = IntArray(2)
        overlay.getLocationOnScreen(origin)
        bounds.offset(-origin[0], -origin[1])
        reveal.layout(bounds.left, bounds.top, bounds.right, bounds.bottom)
        overlay.overlay.add(reveal)
        overlayAttached = true
        dragging = true
        bar.parent?.requestDisallowInterceptTouchEvent(true)
        onDragStart()
        update(event)
        return true
    }

    private fun update(event: MotionEvent) {
        tracker?.addMovement(event)
        val index = event.findPointerIndex(pointer)
        if (index < 0) return
        val dx = event.getX(index) - downX
        direction = if (dx < 0f) -1 else 1
        val page = if (direction < 0) next else previous
        target = page
        progress = if (page == null) 0f else
            ((abs(dx) - slop) / dragDistance(reveal.width).coerceAtLeast(1f)).coerceIn(0f, 1f)
        reveal.invalidate()
    }

    private fun finish(event: MotionEvent, canceled: Boolean) {
        if (!dragging) {
            releaseTracker()
            return
        }
        if (!canceled) update(event)
        tracker?.computeCurrentVelocity(1000)
        val velocity = tracker?.getXVelocity(pointer) ?: 0f
        val dx = event.x - downX
        val fling = progress >= 0.05f && abs(velocity) >= flingSpeed && velocity * dx > 0f
        val page = target?.takeIf { !canceled && (progress >= 0.20f || fling) }
        releaseTracker()
        dragging = false
        settling = true
        bar.parent?.requestDisallowInterceptTouchEvent(false)
        val start = progress
        val end = if (page == null) 0f else 1f
        val animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (ValueAnimator.areAnimatorsEnabled()) (160 + 90 * abs(end - start)).toLong() else 0L
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener {
                val fraction = it.animatedValue as Float
                progress = start + (end - start) * fraction
                if (page != null) {
                    expansion = ((fraction - EXPANSION_START) / (1f - EXPANSION_START)).coerceAtLeast(0f)
                }
                reveal.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (page == null) {
                        clear()
                    } else {
                        handoffPreview = preview(page.id)
                        if (!select(page.id, Runnable { clear() })) clear()
                    }
                }
            })
        }
        animator = animation
        animation.start()
    }

    private fun dragDistance(width: Int) = width * (1f + PREVIEW_SCALE) / 2f

    fun refresh(id: Int) {
        if (overlayAttached && target?.id == id) reveal.invalidate()
    }

    fun clear() {
        releaseTracker()
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
        if (overlayAttached) overlay.overlay.remove(reveal)
        reveal.clearThumbnail()
        overlayAttached = false
        previous = null
        next = null
        target = null
        handoffPreview = null
        progress = 0f
        expansion = 0f
        settling = false
        dragging = false
    }

    private fun releaseTracker() {
        tracker?.recycle()
        tracker = null
        pointer = MotionEvent.INVALID_POINTER_ID
    }
}

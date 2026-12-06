// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.PathInterpolator
import androidx.core.graphics.withTranslation

/** Draws one page image across the viewport and card bounds without laying out a view per frame. */
internal class AeriTabMotion(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clip = RectF()
    private var scale = 1f
    private var left = 0f
    private var top = 0f
    private var animator: ValueAnimator? = null
    private var drawFrame: ((Float) -> Unit)? = null
    private var progress = 0f
    private var radius = 0f

    fun animate(
        bitmap: Bitmap,
        fromScreen: Rect,
        toScreen: Rect,
        opening: Boolean,
        onFrame: (Float) -> Unit,
        onComplete: () -> Unit,
    ) {
        prepare(bitmap, fromScreen, toScreen, opening, onFrame)
        settle(1f, if (opening) 310L else 285L, onComplete)
    }

    fun prepare(
        bitmap: Bitmap,
        fromScreen: Rect,
        toScreen: Rect,
        opening: Boolean,
        onFrame: (Float) -> Unit,
    ) {
        cancel()
        val origin = IntArray(2)
        getLocationOnScreen(origin)
        val from = Rect(fromScreen).apply { offset(-origin[0], -origin[1]) }
        val to = Rect(toScreen).apply { offset(-origin[0], -origin[1]) }
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        paint.shader = shader
        val corner = AeriUi.dp(context, 20).toFloat()
        visibility = VISIBLE
        drawFrame = { fraction ->
            clip.set(
                interpolate(from.left, to.left, fraction),
                interpolate(from.top, to.top, fraction),
                interpolate(from.right, to.right, fraction),
                interpolate(from.bottom, to.bottom, fraction),
            )
            radius = corner * if (opening) fraction else (1f - fraction)
            scale = maxOf(clip.width() / bitmap.width, clip.height() / bitmap.height)
            left = clip.centerX() - bitmap.width * scale / 2
            top = clip.centerY() - bitmap.height * scale / 2
            clip.offset(-left, -top)
            clip.set(clip.left / scale, clip.top / scale, clip.right / scale, clip.bottom / scale)
            onFrame(fraction)
            invalidate()
        }
        seek(0f)
    }

    fun prepare(onFrame: (Float) -> Unit) {
        clear()
        drawFrame = onFrame
        seek(0f)
    }

    fun seek(fraction: Float) {
        progress = fraction.coerceIn(0f, 1f)
        drawFrame?.invoke(progress)
    }

    fun settle(target: Float, time: Long, onComplete: () -> Unit) {
        cancel()
        if (target == progress) {
            onComplete()
            return
        }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = time
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { seek(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    animator = null
                    onComplete()
                }
            })
        }
        animator?.start()
    }

    private fun interpolate(start: Int, end: Int, progress: Float) =
        start + (end - start) * progress

    fun clear() {
        cancel()
        drawFrame = null
        clip.setEmpty()
        paint.shader = null
        visibility = INVISIBLE
    }

    private fun cancel() {
        animator?.removeAllListeners()
        animator?.removeAllUpdateListeners()
        animator?.cancel()
        animator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (clip.isEmpty) return
        val imageScale = scale
        canvas.withTranslation(left, top) {
            scale(imageScale, imageScale)
            val rounding = radius / imageScale
            drawRoundRect(clip, rounding, rounding, paint)
        }
    }
}

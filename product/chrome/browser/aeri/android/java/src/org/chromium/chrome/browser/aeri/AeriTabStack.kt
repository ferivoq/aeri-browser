// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.graphics.withTranslation
import kotlin.math.roundToInt

/** The front card is the current tab, with the newest background tab behind it. */
internal class AeriTabStack(
    context: Context,
    private val stripColor: () -> Int,
    onOpen: () -> Unit,
) : View(context) {
    private class Preview(val id: Int?, val image: Bitmap?, val favicon: Bitmap?) {
        val shader = image?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }

        fun matches(id: Int?, image: Bitmap?, favicon: Bitmap?) =
            this.id == id && this.image === image && this.favicon === favicon
    }

    private class Stack(val front: Preview, val back: Preview) {
        fun find(id: Int?, image: Bitmap?, favicon: Bitmap?) = when {
            front.matches(id, image, favicon) -> front
            back.matches(id, image, favicon) -> back
            else -> null
        }
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val face = RectF()
    private val matrix = Matrix()
    private val landingIcon = AeriUi.icon(context, AeriUi.Icon.TABS, 14)
    private val buttonLocation = IntArray(2)
    private val layerLocation = IntArray(2)
    private var current: Stack? = null
    private var previous: Stack? = null
    private var animator: ValueAnimator? = null
    private var progress = 1f
    private var arrivalLayer: View? = null

    init {
        contentDescription = context.getString(R.string.aeri_show_tabs)
        background = AeriUi.ripple(context, Color.TRANSPARENT, 26)
        isFocusable = true
        setOnClickWithHaptic { onOpen() }
    }

    fun show(
        frontId: Int,
        backId: Int?,
        front: Bitmap?,
        back: Bitmap?,
        fallback: Bitmap?,
        newBackgroundLink: Boolean,
    ) {
        val old = current
        val frontCard = old?.find(frontId, front, fallback) ?: Preview(frontId, front, fallback)
        val backCard = old?.find(backId, back, null) ?: Preview(backId, back, null)
        if (!newBackgroundLink && old != null && old.front === frontCard && old.back === backCard) return
        current = Stack(frontCard, backCard)
        val tabsChanged = old != null && (old.front.id != frontId || old.back.id != backId)
        val previewArrived = old != null && animator == null &&
            ((old.front.image == null && front != null) || (old.back.image == null && back != null))
        val shouldAnimate = if (newBackgroundLink) {
            isAttachedToWindow
        } else {
            (tabsChanged || previewArrived) && isShown && alpha > 0f
        }
        if (shouldAnimate && ValueAnimator.areAnimatorsEnabled()) {
            stopAnimation()
            previous = old
            if (newBackgroundLink) attachArrivalLayer()
            progress = 0f
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (arrivalLayer != null) 560L else 205L
                if (newBackgroundLink) {
                    // Let the dismissing link menu uncover the tab button first.
                    startDelay = 190L
                    interpolator = PathInterpolator(0.28f, 0.05f, 0.2f, 1f)
                } else {
                    interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                }
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                    arrivalLayer?.invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        previous = null
                        removeArrivalLayer()
                        animator = null
                        invalidate()
                    }
                })
            }
            animator?.start()
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    private fun stopAnimation() {
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
        previous = null
        removeArrivalLayer()
        progress = 1f
    }

    private fun attachArrivalLayer() {
        val decor = rootView as? ViewGroup ?: return
        val layer = object : View(context) {
            override fun onDraw(canvas: Canvas) {
                val preview = current?.back ?: return
                getLocationOnScreen(layerLocation)
                this@AeriTabStack.getLocationOnScreen(buttonLocation)
                val opacity = (progress * 9f).coerceAtMost(1f) * (1f - landingProgress())
                val distance = (1f - progress / 0.9f).coerceAtLeast(0f)
                val inward = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f
                canvas.withTranslation(
                    (buttonLocation[0] - layerLocation[0]).toFloat(),
                    (buttonLocation[1] - layerLocation[1]).toFloat(),
                ) {
                    drawCard(canvas, preview, -1f, -dp(112) * distance, opacity,
                        offsetX = dp(42) * distance * inward, scale = 1f + 1.7f * distance,
                        scaleY = 1f + 2.5f * distance,
                        accent = (distance * 3f).coerceAtMost(1f), showPlaceholder = true)
                }
            }
        }.apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        decor.addView(layer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        arrivalLayer = layer
    }

    private fun removeArrivalLayer() {
        arrivalLayer?.let { (it.parent as? ViewGroup)?.removeView(it) }
        arrivalLayer = null
    }

    private fun landingProgress() = ((progress - 0.78f) / 0.22f).coerceIn(0f, 1f)

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = Button::class.java.name
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stack = current ?: return
        val old = previous
        if (old != null) {
            if (old.back.id != stack.back.id && old.back.id != stack.front.id) {
                drawCard(canvas, old.back, -1f, -dp(4) * progress, 1f - progress)
            }
            if (old.front.id != stack.front.id && old.front.id != stack.back.id) {
                drawCard(canvas, old.front, 1f, -dp(4) * progress, 1f - progress)
            }
        }
        if (arrivalLayer != null) {
            drawCard(canvas, stack.back, -1f, 0f, landingProgress())
        } else {
            drawSlot(canvas, stack.back, old, front = false)
        }
        drawSlot(canvas, stack.front, old, front = true)
    }

    private fun drawSlot(canvas: Canvas, preview: Preview, old: Stack?, front: Boolean) {
        val end = if (front) 1f else -1f
        if (old == null) {
            drawCard(canvas, preview, end, 0f, 1f)
            return
        }
        val start = when (preview.id) {
            old.front.id -> 1f
            old.back.id -> -1f
            else -> null
        }
        if (start == null) {
            drawCard(canvas, preview, end, dp(6) * (1f - progress), progress)
        } else {
            val from = if (start > 0f) old.front else old.back
            val slot = start + (end - start) * progress
            if (from.image == null && preview.image != null) {
                drawCard(canvas, from, slot, 0f, 1f)
                drawCard(canvas, preview, slot, 0f, progress)
            } else {
                drawCard(canvas, preview, slot, 0f, 1f)
            }
        }
    }

    @SuppressLint("UseKtx") // The Chromium target exposes AndroidX Core without its KTX helpers.
    private fun drawCard(
        canvas: Canvas,
        preview: Preview,
        slot: Float,
        offsetY: Float,
        opacity: Float,
        offsetX: Float = 0f,
        scale: Float = 1f,
        scaleY: Float = scale,
        accent: Float = 0f,
        showPlaceholder: Boolean = false,
    ) {
        val x = width / 2f + dp(7) * slot + offsetX
        val y = height / 2f - dp(6) * slot + offsetY
        val saved = canvas.save()
        // Figma angles are counterclockwise-positive. Android's canvas rotates clockwise.
        canvas.rotate(15f * slot, x, y)
        canvas.scale(scale, scaleY, x, y)
        face.set(x - dp(12), y - dp(12), x + dp(12), y + dp(12))
        if (slot > 0f) {
            val separation = dp(1)
            paint.color = stripColor()
            paint.alpha = (255f * opacity).roundToInt()
            canvas.drawRoundRect(
                face.left - separation, face.top - separation,
                face.right + separation, face.bottom + separation,
                dp(4) + separation, dp(4) + separation, paint,
            )
        }
        val surface = if (slot > 0f) AeriUi.GROUP else if (preview.id != null) AeriUi.PILL else AeriUi.FIELD
        paint.color = AeriUi.color(context, surface)
        paint.alpha = (255f * opacity).roundToInt()
        val image = preview.image
        val shader = preview.shader
        if (shader != null && image != null) {
            val scale = maxOf(face.width() / image.width, face.height() / image.height)
            matrix.setScale(scale, scale)
            matrix.postTranslate(face.centerX() - image.width * scale / 2, face.top)
            shader.setLocalMatrix(matrix)
            paint.shader = shader
        }
        canvas.drawRoundRect(face, dp(4), dp(4), paint)
        paint.shader = null
        if (accent > 0f) {
            paint.color = AeriUi.accent(context)
            paint.alpha = (255f * opacity * accent).roundToInt()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1)
            canvas.drawRoundRect(face, dp(4), dp(4), paint)
            paint.style = Paint.Style.FILL
        }
        if (image == null) {
            preview.favicon?.let {
                paint.alpha = (255f * opacity).roundToInt()
                face.set(x - dp(6), y - dp(6), x + dp(6), y + dp(6))
                canvas.drawBitmap(it, null, face, paint)
            }
            if (showPlaceholder && preview.favicon == null) {
                landingIcon.alpha = (255f * opacity * accent).roundToInt()
                landingIcon.setBounds((x - dp(7)).roundToInt(), (y - dp(7)).roundToInt(),
                    (x + dp(7)).roundToInt(), (y + dp(7)).roundToInt())
                landingIcon.draw(canvas)
            }
        }
        canvas.restoreToCount(saved)
    }

    private fun dp(size: Int) = AeriUi.dp(context, size).toFloat()
}

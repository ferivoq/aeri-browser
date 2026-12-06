// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import androidx.core.graphics.withClip
import kotlin.math.cos
import kotlin.math.min

/** The upper face stays in front while the lower face folds behind the crease. */
internal class AeriFoldPreview(
    context: Context,
    private val bitmap: Bitmap,
    private val overPage: Boolean = false,
) : View(context) {
    data class Preview(val bitmap: Bitmap, val origin: RectF? = null, val presented: (() -> Unit)? = null)

    private val upper = Rect(0, 0, bitmap.width, bitmap.height / 2)
    private val lower = Rect(0, upper.bottom, bitmap.width, bitmap.height)
    private val face = RectF()
    private val flap = RectF()
    private val outline = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var fold = if (overPage) 0f else 1f
    private var initialFace: RectF? = null
    private var initialWeight = 0f

    fun progress(value: Float, from: RectF? = null, weight: Float = 0f) {
        fold = value.coerceIn(0f, 1f)
        initialFace = from
        initialWeight = weight
        invalidate()
    }

    fun cardOnScreen(): RectF {
        val location = IntArray(2)
        getLocationOnScreen(location)
        layoutFace()
        return RectF(
            location[0] + face.left * scaleX,
            location[1] + face.top * scaleY,
            location[0] + face.right * scaleX,
            location[1] + face.bottom * scaleY,
        )
    }

    fun visibleCardOnScreen(): RectF? {
        val visible = Rect()
        layoutFace()
        return if (isShown && getLocalVisibleRect(visible) &&
            visible.left <= face.left && visible.top <= face.top &&
            visible.right >= face.right && visible.bottom >= face.bottom
        ) cardOnScreen() else null
    }

    private fun layoutFace() {
        val scale = if (overPage) 1f - 0.24f * fold
            else min(width / bitmap.width.toFloat(), height / upper.height().coerceAtLeast(1).toFloat())
        val cardWidth = if (overPage) width * scale else bitmap.width * scale
        val halfHeight = if (overPage) height * scale * 0.5f else upper.height() * scale
        val centerY = if (overPage) height * (0.25f + 0.16f * fold) else height * 0.5f
        face.set((width - cardWidth) * 0.5f, centerY - halfHeight * 0.5f,
            (width + cardWidth) * 0.5f, centerY + halfHeight * 0.5f)
        initialFace?.let { start ->
            face.left += (start.left - face.left) * initialWeight
            face.top += (start.top - face.top) * initialWeight
            face.right += (start.right - face.right) * initialWeight
            face.bottom += (start.bottom - face.bottom) * initialWeight
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        layoutFace()
        val radius = AeriUi.dp(context, if (overPage) 12 else 16) * fold
        val angle = cos(fold * Math.PI).toFloat()
        if (overPage && angle > 0.001f) {
            val bottom = face.bottom + face.height() * angle
            val taper = face.width() * 0.11f * (1f - angle)
            flap.set(face.left, face.bottom, face.right, bottom)
            outline.rewind()
            outline.moveTo(face.left, face.bottom)
            outline.lineTo(face.right, face.bottom)
            outline.lineTo(face.right - taper, bottom)
            outline.lineTo(face.left + taper, bottom)
            outline.close()
            canvas.withClip(outline) {
                paint.color = Color.WHITE
                drawBitmap(bitmap, lower, flap, paint)
                paint.color = Color.BLACK
                paint.alpha = ((1f - angle) * 135f).toInt()
                drawRect(flap, paint)
            }
        }
        outline.rewind()
        outline.addRoundRect(face, radius, radius, Path.Direction.CW)
        canvas.withClip(outline) {
            paint.color = Color.WHITE
            drawBitmap(bitmap, upper, face, paint)
        }
    }
}

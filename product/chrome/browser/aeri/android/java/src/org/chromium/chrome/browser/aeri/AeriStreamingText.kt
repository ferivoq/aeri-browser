// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.text.Spanned
import android.widget.TextView

/** Reveals fresh text with a feathered edge without restyling glyphs on each frame. */
@SuppressLint("UseKtx")
internal class AeriStreamingText(context: Context) : TextView(context) {
    private class Reveal(val start: Int, val end: Int, val time: Long) {
        val path = Path()
        val bounds = RectF()
    }

    private val reveals = mutableListOf<Reveal>()
    private val clip = Rect()
    private val matrix = Matrix()
    private val fade = LinearGradient(0f, 0f, 0f, 1f, 0, 0xe6000000.toInt(), Shader.TileMode.CLAMP)
    private val mask = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        blendMode = BlendMode.DST_OUT
        shader = fade
    }
    private var shown = ""
    private var layoutWidth = -1
    private var pathsDirty = false

    init {
        setTextColor(AeriUi.color(context, AeriUi.TEXT))
        textSize = 16f
    }

    fun display(content: CharSequence, animate: Boolean) {
        val updated = content.toString()
        if (updated == shown) {
            // A closing Markdown delimiter can change emphasis without adding visible glyphs.
            if (content is Spanned && content !== text) {
                pathsDirty = true
                text = content
            }
            return
        }
        val now = SystemClock.uptimeMillis()
        val stable = shown.commonPrefixWith(updated).length
        if (animate && ValueAnimator.areAnimatorsEnabled() && isShown) {
            reveals.removeAll { it.end > stable || now - it.time >= REVEAL_MS }
            if (stable < updated.length) reveals.add(Reveal(stable, updated.length, now))
        } else {
            reveals.clear()
        }
        shown = updated
        pathsDirty = true
        text = content
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        reveals.removeAll { now - it.time >= REVEAL_MS }
        val textLayout = layout
        if (reveals.isEmpty() || textLayout == null || !canvas.getClipBounds(clip)) {
            super.onDraw(canvas)
            return
        }

        val x = compoundPaddingLeft.toFloat()
        val y = totalPaddingTop.toFloat()
        if (pathsDirty || layoutWidth != textLayout.width) {
            reveals.forEach { reveal ->
                textLayout.getSelectionPath(reveal.start, reveal.end, reveal.path)
                reveal.path.computeBounds(reveal.bounds, true)
            }
            layoutWidth = textLayout.width
            pathsDirty = false
        }

        val top = y + reveals.first().bounds.top
        val bottom = y + reveals.last().bounds.bottom
        if (top >= clip.bottom || bottom <= clip.top || bottom <= top) {
            super.onDraw(canvas)
            return
        }
        // The mask only needs the new text's visible rows. The rest draws directly.
        val begin = maxOf(top, clip.top.toFloat())
        val end = minOf(bottom, clip.bottom.toFloat())
        if (begin > clip.top || end < clip.bottom) {
            val stable = canvas.save()
            canvas.clipOutRect(clip.left.toFloat(), begin, clip.right.toFloat(), end)
            super.onDraw(canvas)
            canvas.restoreToCount(stable)
        }

        val layer = canvas.saveLayer(clip.left.toFloat(), begin, clip.right.toFloat(), end, null)
        canvas.clipRect(clip.left.toFloat(), begin, clip.right.toFloat(), end)
        super.onDraw(canvas)
        canvas.translate(x, y)
        val feather = lineHeight.toFloat().coerceAtLeast(1f)
        reveals.forEach { reveal ->
            val phase = ((now - reveal.time).toFloat() / REVEAL_MS).coerceIn(0f, 1f)
            val eased = 1f - (1f - phase) * (1f - phase)
            val edge = reveal.bounds.top - feather + (reveal.bounds.height() + feather) * eased
            matrix.setScale(1f, feather)
            matrix.postTranslate(0f, edge)
            fade.setLocalMatrix(matrix)
            canvas.drawPath(reveal.path, mask)
        }
        canvas.restoreToCount(layer)
        postInvalidateOnAnimation()
    }

    private companion object {
        const val REVEAL_MS = 190L
    }
}

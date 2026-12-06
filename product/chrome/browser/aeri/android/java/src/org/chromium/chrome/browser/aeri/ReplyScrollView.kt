// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.exp
import kotlin.math.roundToInt

/** Follows the last line of the active reply, even when source cards or controls sit below it. */
internal class ReplyScrollView(
    context: Context,
    private val content: ViewGroup,
    private var following: Boolean,
    private val onFollowChanged: (Boolean) -> Unit,
) : ScrollView(context) {
    private val bounds = Rect()
    private val margin = AeriUi.dp(context, 16)
    private var reply: View? = null
    private var finished = false
    private var touching = false
    private var movingReply = false
    private var inLayoutPass = false
    private var queued = false
    private var lastFrame = 0L
    private val advance = Runnable { advanceReply() }

    init {
        isFillViewport = true
        addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    fun beginReply() {
        clearReply()
        updateFollowing(true)
    }

    fun follow(view: View) {
        reply = view
        finished = false
        schedule()
    }

    fun finishReply() {
        finished = true
        if (following) schedule() else clearReply()
    }

    fun clearReply() {
        reply = null
        stop()
    }

    private fun updateFollowing(value: Boolean) {
        if (value == following) return
        following = value
        onFollowChanged(value)
        if (value) schedule() else stop()
    }

    private fun stop() {
        removeCallbacks(advance)
        queued = false
        lastFrame = 0L
    }

    private fun schedule() {
        if (queued || !following || touching || reply == null || !isAttachedToWindow || !isShown) return
        queued = true
        postOnAnimation(advance)
    }

    private fun targetY(): Int {
        val anchor = reply ?: return scrollY
        if (!anchor.isShown || anchor.height == 0) return scrollY
        anchor.getDrawingRect(bounds)
        content.offsetDescendantRectToMyCoords(anchor, bounds)
        val end = bounds.bottom - anchor.paddingBottom + margin + content.paddingBottom
        return (end - height).coerceIn(0, (content.height - height).coerceAtLeast(0))
    }

    private fun advanceReply() {
        queued = false
        if (!following || touching || !isShown || (findFocus() as? TextView)?.hasSelection() == true) {
            lastFrame = 0L
            return
        }
        // Text updates schedule a layout. Its new line positions are available after onLayout.
        if (isLayoutRequested) return
        val distance = targetY() - scrollY
        if (distance <= 0) {
            lastFrame = 0L
            if (finished) reply = null
            return
        }
        val now = SystemClock.uptimeMillis()
        val elapsed = if (lastFrame == 0L) 16L else (now - lastFrame).coerceIn(1L, 48L)
        lastFrame = now
        val step = if (ValueAnimator.areAnimatorsEnabled()) {
            val eased = distance * (1 - exp(-elapsed / 60.0))
            eased.roundToInt().coerceIn(1, (height * elapsed / 350L).toInt().coerceAtLeast(1))
        } else distance
        movingReply = true
        scrollBy(0, step)
        movingReply = false
        if (step < distance) {
            schedule()
        } else {
            lastFrame = 0L
            if (finished) reply = null
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        inLayoutPass = true
        super.onLayout(changed, l, t, r, b)
        inLayoutPass = false
        schedule()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touching = true
            stop()
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            schedule()
        }
        return handled
    }

    override fun onScrollChanged(x: Int, y: Int, oldX: Int, oldY: Int) {
        super.onScrollChanged(x, y, oldX, oldY)
        if (reply == null || movingReply || inLayoutPass) return
        // Insets, focus restoration and text reflow also move ScrollView. Only a reading gesture
        // should pause following the reply.
        if (touching && y < oldY) updateFollowing(false)
        if (y > oldY && !following && y >= targetY() - margin) updateFollowing(true)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val handled = super.performAccessibilityAction(action, arguments)
        if (handled && action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) updateFollowing(false)
        return handled
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }
}

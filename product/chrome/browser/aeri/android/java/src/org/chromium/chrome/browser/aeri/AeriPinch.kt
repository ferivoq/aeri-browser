// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.hypot

/** Lets shallow pinches reach the page and claims a deliberate inward fold. */
internal class AeriPinch(
    private val activity: Activity,
    private val bounds: () -> Rect?,
    private val atMinimumZoom: () -> Boolean,
    private val capture: (AeriPageCapture.Result) -> Unit,
    private val captureBar: () -> AeriPageCapture.Frame?,
    private val summarize: (AeriFoldPreview.Preview?) -> Unit,
    private val onBarHidden: (Boolean) -> Unit,
) {
    private var initialSpan = 0f
    private var amount = 0f
    private var claimed = false
    private var sequence = 0
    private var frame: AeriPageCapture.Frame? = null
    private var overlay: AeriFoldPreview? = null
    private var foldStage: FrameLayout? = null
    private var barImage: ImageView? = null
    private var spring: ValueAnimator? = null
    private var finishing = false

    fun onTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> clear()
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount != 2 || claimed) return claimed
                // A pinch that begins zoomed in stays a page gesture even if it reaches minimum scale.
                if (!atMinimumZoom()) return false
                val viewport = bounds() ?: return false
                if (!viewport.contains(event.rawX.toInt(), event.rawY.toInt())) return false
                val distance = span(event)
                if (distance < AeriUi.dp(activity, 74)) return false
                initialSpan = distance
                val token = ++sequence
                capture { image ->
                    if (sequence == token) {
                        frame = image
                        if (claimed) updateOverlay()
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount != 2 || initialSpan <= 0f) return claimed
                val ratio = span(event) / initialSpan
                if (!claimed && (ratio > 1.10f || (ratio < 0.83f && !atMinimumZoom()))) {
                    initialSpan = 0f
                    sequence++
                    frame = null
                    return false
                }
                if (frame != null && (ratio < 0.83f || claimed)) {
                    claimed = true
                    amount = ((0.83f - ratio) / 0.34f).coerceIn(0f, 1f)
                    updateOverlay()
                }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val consumed = claimed
                val commit = consumed && amount >= 0.48f &&
                    event.actionMasked != MotionEvent.ACTION_CANCEL
                val snapshot = frame
                initialSpan = 0f
                claimed = false
                sequence++
                frame = null
                if (commit) {
                    snapshot?.let(::finishFold)
                } else if (consumed) {
                    settle()
                }
                return consumed
            }
        }
        return claimed
    }

    fun clear() {
        initialSpan = 0f
        claimed = false
        sequence++
        frame = null
        spring?.cancel()
        spring = null
        removeOverlay()
    }

    fun onPageChanged() {
        if (!finishing) clear()
    }

    fun unfold(
        snapshot: AeriPageCapture.Frame,
        card: RectF?,
        outgoing: AeriPageCapture.Frame?,
        onRevealed: (Runnable) -> Unit,
    ) {
        clear()
        finishing = true
        val view = showOverlay(snapshot, outgoing)
        val stage = requireNotNull(foldStage)
        val origin = screenOrigin(activity.window.decorView)
        val summary = stage.getChildAt(0).takeIf { outgoing != null }
        val start = card?.let {
            RectF(it).apply { offset(-snapshot.bounds.left.toFloat(), -snapshot.bounds.top.toFloat()) }
        }
        slideOutBar(stage, origin)
        onBarHidden(true)
        view.progress(1f, start, 1f)
        spring = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 550L
            interpolator = PathInterpolator(0.24f, 0f, 0.34f, 1f)
            addUpdateListener { animator ->
                val elapsed = animator.animatedValue as Float
                val lift = (elapsed / 0.44f).coerceAtMost(1f)
                val fold = 1f - ((elapsed - 0.37f) / 0.63f).coerceIn(0f, 1f)
                view.progress(fold, start, 1f - lift)
                summary?.alpha = 1f - (elapsed / 0.24f).coerceAtMost(1f)
                if (elapsed == 1f) {
                    onRevealed(Runnable { if (overlay === view) removeOverlay() })
                }
            }
            start()
        }
    }

    private fun span(event: MotionEvent) = hypot(
        event.getX(1) - event.getX(0), event.getY(1) - event.getY(0),
    )

    private fun updateOverlay() {
        val snapshot = frame ?: return
        val view = overlay ?: showOverlay(snapshot).also {
            val stage = requireNotNull(foldStage)
            slideOutBar(stage, screenOrigin(activity.window.decorView))
            onBarHidden(true)
        }
        view.progress(amount)
    }

    private fun showOverlay(
        snapshot: AeriPageCapture.Frame,
        outgoing: AeriPageCapture.Frame? = null,
    ): AeriFoldPreview {
        val decor = activity.window.decorView as ViewGroup
        val origin = screenOrigin(decor)
        val stage = FrameLayout(activity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(
                AeriAiTabs.foldBackground(activity), AeriAiTabs.foldNavigationBarColor(activity),
            ))
        }
        outgoing?.let { addFrame(stage, it, origin) }
        val view = AeriFoldPreview(activity, snapshot.bitmap, overPage = true)
        stage.addView(view, frameLayout(snapshot, origin))
        decor.addView(stage, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        foldStage = stage
        overlay = view
        return view
    }

    private fun screenOrigin(view: View) = IntArray(2).also(view::getLocationOnScreen)

    private fun frameLayout(frame: AeriPageCapture.Frame, origin: IntArray) =
        FrameLayout.LayoutParams(frame.bounds.width(), frame.bounds.height()).apply {
            leftMargin = frame.bounds.left - origin[0]
            topMargin = frame.bounds.top - origin[1]
        }

    private fun addFrame(stage: ViewGroup, frame: AeriPageCapture.Frame, origin: IntArray) =
        ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            setImageBitmap(frame.bitmap)
            stage.addView(this, frameLayout(frame, origin))
        }

    private fun slideOutBar(stage: ViewGroup, origin: IntArray) {
        val frame = captureBar() ?: return
        // Clip the moving copy to its slot, including above any transparent navigation bar.
        val cover = FrameLayout(activity)
        stage.addView(cover, frameLayout(frame, origin))
        val image = addFrame(cover, frame, intArrayOf(frame.bounds.left, frame.bounds.top))
        barImage = image
        if (ValueAnimator.areAnimatorsEnabled()) {
            image.animate().translationY(frame.bounds.height().toFloat())
                .setDuration(235L).setInterpolator(PathInterpolator(0.24f, 0f, 0.22f, 1f)).start()
        } else image.visibility = View.GONE
    }

    private fun finishFold(snapshot: AeriPageCapture.Frame) {
        val view = overlay ?: run {
            summarize(null)
            return
        }
        finishing = true
        val handoff = {
            view.progress(1f)
            val complete = { if (overlay === view) removeOverlay() }
            summarize(AeriFoldPreview.Preview(snapshot.bitmap, view.cardOnScreen(), complete))
            view.postDelayed(complete, 1800L)
        }
        if (!ValueAnimator.areAnimatorsEnabled() || amount >= 0.995f) {
            handoff()
            return
        }
        spring = ValueAnimator.ofFloat(amount, 1f).apply {
            duration = 210
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { animator ->
                val fold = animator.animatedValue as Float
                view.progress(fold)
                if (fold == 1f) handoff()
            }
            start()
        }
    }

    private fun settle() {
        if (overlay == null || !ValueAnimator.areAnimatorsEnabled()) {
            removeOverlay()
            return
        }
        spring = ValueAnimator.ofFloat(amount, 0f).apply {
            duration = 170
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { animator ->
                val progress = animator.animatedValue as Float
                overlay?.progress(progress)
                if (progress == 0f) removeOverlay()
            }
            start()
        }
    }

    private fun removeOverlay() {
        barImage?.animate()?.cancel()
        barImage = null
        foldStage?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            foldStage = null
            onBarHidden(false)
        }
        overlay = null
        finishing = false
    }
}

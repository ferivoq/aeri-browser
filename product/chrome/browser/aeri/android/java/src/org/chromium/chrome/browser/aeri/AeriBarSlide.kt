// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.view.animation.PathInterpolator

/** Slides either bottom bar out of its viewport while a surface covers it. */
internal class AeriBarSlide(private val render: (Float) -> Unit) {
    var progress = 0f
        private set
    private var target = 0f
    private var animator: ValueAnimator? = null

    fun move(covered: Boolean, animate: Boolean) {
        val destination = if (covered) 1f else 0f
        if (animate && target == destination) return
        animator?.cancel()
        animator = null
        target = destination
        if (!animate || progress == destination || !ValueAnimator.areAnimatorsEnabled()) {
            update(destination)
            return
        }
        animator = ValueAnimator.ofFloat(progress, destination).apply {
            duration = if (covered) 235L else 320L
            interpolator = PathInterpolator(0.24f, 0f, 0.22f, 1f)
            addUpdateListener { update(it.animatedValue as Float) }
            start()
        }
    }

    private fun update(value: Float) {
        progress = value
        render(value)
    }
}

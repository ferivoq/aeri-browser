// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.PathInterpolator
import android.widget.FrameLayout

/** Reveals the browser after Android brings it forward for a web link from another app. */
@SuppressLint("UseKtx") // Aeri uses the Java AndroidX Core library.
object AeriAppEntry {
    @JvmStatic
    fun isWebLink(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_VIEW) return false
        val uri = intent.data ?: return false
        return (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
            !uri.host.isNullOrBlank()
    }

    @JvmStatic
    fun onExternalLink(activity: Activity, intent: Intent) {
        if (!isWebLink(intent)) return
        val decor = activity.window.decorView
        val handler = decor.getTag(R.id.aeri_external_link_handler) as? Runnable
        if (handler == null) decor.setTag(R.id.aeri_external_link_handler, true)
        else handler.run()
        reveal(activity)
    }

    internal fun setExternalLinkHandler(activity: Activity, handler: Runnable?) {
        val decor = activity.window.decorView
        val pending = decor.getTag(R.id.aeri_external_link_handler) == true
        decor.setTag(R.id.aeri_external_link_handler, handler)
        if (pending) handler?.run()
    }

    internal fun reveal(activity: Activity) {
        val decor = activity.window.decorView as? ViewGroup ?: return
        (decor.getTag(R.id.aeri_app_entry) as? Entry)?.finish()
        if (activity.isFinishing || activity.isDestroyed || !ValueAnimator.areAnimatorsEnabled()) return
        val content = decor.findViewById<View>(android.R.id.content) ?: return
        if (!content.isLaidOut || !content.isAttachedToWindow) return
        // The floating controls live beside the content root; the classic controls live inside it.
        val targets = listOfNotNull(content, decor.findViewById<View>(R.id.aeri_floating_bar))
            .filter { it.visibility == View.VISIBLE && it.width > 0 }
        if (targets.isEmpty()) return
        Entry(decor, targets).also {
            decor.setTag(R.id.aeri_app_entry, it)
            it.start()
        }
    }

    private class Entry(private val decor: ViewGroup, views: List<View>) : View.OnAttachStateChangeListener {
        private class Target(val view: View) {
            val x = view.translationX
            val alpha = view.alpha
            val scaleX = view.scaleX
            val scaleY = view.scaleY

            fun apply(remaining: Float, distance: Float) {
                view.translationX = x + distance * remaining
                view.alpha = alpha * (1f - 0.12f * remaining)
                view.scaleX = scaleX * (1f - 0.02f * remaining)
                view.scaleY = scaleY * (1f - 0.02f * remaining)
            }
        }

        private val targets = views.map(::Target)
        private val backdrop = View(decor.context).apply {
            background = AeriUi.backdrop(context)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
        }
        private val distance = minOf(decor.width * 0.12f, AeriUi.dp(decor.context, 60).toFloat()) *
            if (decor.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
        private var finished = false
        private val startOnDraw = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!decor.isShown || decor.windowVisibility != View.VISIBLE) return true
                decor.viewTreeObserver.removeOnPreDrawListener(this)
                if (ValueAnimator.areAnimatorsEnabled()) animator.start() else finish()
                return true
            }
        }
        private val animator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 360L
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { animation ->
                val remaining = animation.animatedValue as Float
                targets.forEach { it.apply(remaining, distance) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = finish()
                override fun onAnimationCancel(animation: Animator) = finish()
            })
        }

        fun start() {
            decor.addView(backdrop, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            decor.addOnAttachStateChangeListener(this)
            targets.forEach { it.apply(1f, distance) }
            // onNewIntent can arrive while the task is still hidden. Start on its first draw,
            // rather than spending the animation before Android displays the browser window.
            decor.viewTreeObserver.addOnPreDrawListener(startOnDraw)
            decor.invalidate()
        }

        fun finish() {
            if (finished) return
            finished = true
            animator.cancel()
            if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnPreDrawListener(startOnDraw)
            targets.forEach { it.apply(0f, 0f) }
            decor.removeOnAttachStateChangeListener(this)
            decor.removeView(backdrop)
            if (decor.getTag(R.id.aeri_app_entry) === this) decor.setTag(R.id.aeri_app_entry, null)
        }

        override fun onViewDetachedFromWindow(view: View) = finish()
        override fun onViewAttachedToWindow(view: View) = Unit
    }
}

// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import org.chromium.base.Callback

/** Aeri's touch menu for links and media. The browser handles the selected action. */
internal class AeriLinkMenu(
    private val activity: Activity,
    title: String,
    url: String,
    private val kind: Kind,
    groups: List<List<Action>>,
    onSelect: Callback<Int>,
    onShown: Runnable,
    onClosed: Runnable,
) {
    enum class Kind(val icon: AeriUi.Icon?, val title: Int, val closeLabel: Int) {
        LINK(null, R.string.aeri_link_actions, R.string.aeri_close_link_menu),
        IMAGE(AeriUi.Icon.IMAGE, R.string.aeri_image_actions, R.string.aeri_close_image_menu),
        VIDEO(AeriUi.Icon.FILM, R.string.aeri_video_actions, R.string.aeri_close_video_menu),
    }

    fun interface VisibilityListener {
        fun onVisibilityChanged(menu: AeriLinkMenu, visible: Boolean)
    }

    class Action(
        val id: Int,
        val label: CharSequence,
        val icon: AeriUi.Icon,
        val enabled: Boolean,
        val shortcutId: Int,
        val shortcutLabel: CharSequence?,
        val shortcutIcon: Drawable?,
    )

    private val dialog = ComponentDialog(activity, android.R.style.Theme_Material_NoActionBar)
    private val scrim = View(activity).apply {
        setBackgroundColor(Color.BLACK)
        alpha = 0f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val sheet = FrameLayout(activity).apply {
        isClickable = true
        background = AeriUi.surface(activity, AeriUi.SURFACE, 32, topOnly = true)
        clipToOutline = true
        visibility = View.INVISIBLE
    }
    private var closing = false
    private val thumbnail = ImageView(activity).apply {
        background = AeriUi.surface(activity, AeriUi.GROUP, 12)
        clipToOutline = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        kind.icon?.let { setImageDrawable(AeriUi.icon(activity, it)) }
        scaleType = ImageView.ScaleType.CENTER_INSIDE
    }
    private val root = FrameLayout(activity).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { close() }
    }

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(18), dp(16), dp(18), dp(18))
        }
        val caption = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(AeriUi.text(activity, 19f).apply {
                text = title.ifBlank {
                    activity.getString(kind.title)
                }
                setTypeface(typeface, Typeface.BOLD)
                ellipsize = TextUtils.TruncateAt.END
                maxLines = 1
                isAccessibilityHeading = true
            })
            if (url.isNotBlank()) {
                addView(AeriUi.text(activity, 13f, AeriUi.MUTED).apply {
                    text = url
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    textDirection = View.TEXT_DIRECTION_LTR
                })
            }
        }
        val header = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            if (kind.icon != null) {
                val image = kind == Kind.IMAGE
                addView(thumbnail, LinearLayout.LayoutParams(dp(if (image) 60 else 44), dp(if (image) 50 else 44))
                    .apply { marginEnd = dp(12) })
            }
            addView(caption, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(AeriUi.button(activity, AeriUi.Icon.CLOSE, kind.closeLabel) { close() },
                LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        body.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })
        groups.forEach { actions ->
            val group = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = AeriUi.surface(activity, AeriUi.GROUP, 18)
                clipToOutline = true
            }
            actions.forEachIndexed { index, action ->
                if (index > 0) group.addView(View(activity).apply {
                    setBackgroundColor(AeriUi.color(activity, AeriUi.SURFACE))
                }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
                val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
                val button = LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(52)
                    setPaddingRelative(dp(16), dp(6), dp(12), dp(6))
                    background = AeriUi.ripple(activity, Color.TRANSPARENT, 14)
                    addView(ImageView(activity).apply {
                        setImageDrawable(AeriUi.icon(activity, action.icon))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(13) })
                    addView(AeriUi.text(activity, 15f).apply { text = action.label },
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    setOnClickWithHaptic { choose(action.id, onSelect) }
                    isFocusable = true
                    AeriUi.enable(this, action.enabled)
                }
                row.addView(button, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (action.shortcutId != 0 && action.shortcutIcon != null) {
                    row.addView(ImageButton(activity).apply {
                        contentDescription = action.shortcutLabel
                        setImageDrawable(action.shortcutIcon)
                        scaleType = ImageView.ScaleType.CENTER_INSIDE
                        setPadding(dp(12), dp(12), dp(12), dp(12))
                        background = AeriUi.ripple(activity, Color.TRANSPARENT, 24)
                        setOnClickWithHaptic { choose(action.shortcutId, onSelect) }
                        AeriUi.enable(this, action.enabled)
                    }, LinearLayout.LayoutParams(dp(48), dp(48)))
                }
                group.addView(row)
            }
            body.addView(group, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }
        sheet.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(sheet, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            root.setPadding(0, safe.top + dp(8), 0, 0)
            sheet.setPadding(safe.left, 0, safe.right, safe.bottom)
            insets
        }
        dialog.setContentView(root)
        dialog.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = close()
        })
        dialog.setOnShowListener {
            notifyVisibility(true)
            onShown.run()
            sheet.doOnLayout {
                if (dialog.isShowing && !closing) {
                    val animate = ValueAnimator.areAnimatorsEnabled()
                    sheet.translationY = if (animate) sheet.height.toFloat() else 0f
                    sheet.visibility = View.VISIBLE
                    if (animate) {
                        sheet.animate().translationY(0f).setDuration(AeriUi.SHEET_OPEN_DURATION_MS)
                            .setInterpolator(AeriUi.sheetOpeningMotion()).start()
                        scrim.animate().alpha(0.4f).setDuration(235L).start()
                    } else {
                        scrim.alpha = 0.4f
                    }
                }
            }
        }
        dialog.setOnDismissListener {
            sheet.animate().cancel()
            scrim.animate().cancel()
            notifyVisibility(false)
            onClosed.run()
        }
    }

    @Suppress("DEPRECATION") // Keep the navigation area transparent on older Android versions too.
    fun show() {
        val window = dialog.window ?: return
        window.setBackgroundDrawable(AeriUi.surface(activity, Color.TRANSPARENT, 0))
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setWindowAnimations(0)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        dialog.show()
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        WindowCompat.getInsetsController(window, root).isAppearanceLightNavigationBars = false
        ViewCompat.requestApplyInsets(root)
    }

    fun dismiss() = dialog.dismiss()

    private fun close() {
        if (closing || !dialog.isShowing) return
        closing = true
        if (!ValueAnimator.areAnimatorsEnabled() || sheet.height == 0) {
            dismiss()
            return
        }
        sheet.animate().translationY(sheet.height.toFloat()).setDuration(250L)
            .setInterpolator(AeriUi.sheetOpeningMotion()).withEndAction { dismiss() }.start()
        scrim.animate().alpha(0f).setDuration(250L).start()
    }

    private fun notifyVisibility(visible: Boolean) {
        val listener = activity.window.decorView.getTag(R.id.aeri_context_menu_visibility_listener)
        (listener as? VisibilityListener)?.onVisibilityChanged(this, visible)
    }

    fun setImageThumbnail(bitmap: Bitmap?) {
        if (bitmap != null && dialog.isShowing) {
            thumbnail.scaleType = ImageView.ScaleType.CENTER_CROP
            thumbnail.setImageBitmap(bitmap)
        }
    }

    private fun choose(id: Int, onSelect: Callback<Int>) {
        if (closing) return
        if (!activity.isFinishing && !activity.isDestroyed) onSelect.onResult(id)
        dismiss()
    }

    private fun dp(size: Int) = AeriUi.dp(activity, size)
}

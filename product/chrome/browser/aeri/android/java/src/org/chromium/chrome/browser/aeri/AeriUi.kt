// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentDialog
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import kotlin.math.roundToInt

internal fun View.setOnClickWithHaptic(listener: (View) -> Unit) {
    setOnClickListener { view ->
        val feedback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(feedback)
        listener(view)
    }
}

/** Native View styling shared by the browsing controls, sheets and tab overview. */
internal object AeriUi {
    const val SURFACE = 0xff2d2e32.toInt()
    const val PRIVATE_SURFACE = 0xff202127.toInt()
    const val INCOGNITO_BACKGROUND = 0xff21172f.toInt()
    const val INCOGNITO_SURFACE = 0xff302047.toInt()
    const val INCOGNITO_FIELD = 0xff443160.toInt()
    const val INCOGNITO_PILL = 0xff6845a3.toInt()
    const val INCOGNITO_ICON = 0xffe6d8ff.toInt()
    const val GROUP = 0xff3d3e42.toInt()
    const val FIELD = 0xff4f5052.toInt()
    const val PILL = 0xff626365.toInt()
    const val TEXT = 0xfffafafa.toInt()
    const val MUTED = 0xffc5c5cb.toInt()
    private const val ACCENT = 0xffe0badd.toInt()
    private const val ON_ACCENT = 0xff342932.toInt()
    private const val ON_PILL = 0xfffdfdfd.toInt()
    const val PLUM = 0xff682343.toInt()
    const val INDIGO = 0xff303962.toInt()
    const val MARGIN = 18
    const val GAP = 12
    const val TARGET = 48
    const val STRIP_HEIGHT = 58
    const val PAGE_INFO_RADIUS = 16
    const val SHEET_RADIUS = 46
    const val SHEET_OPEN_DURATION_MS = 395L

    fun sheetOpeningMotion() = PathInterpolator(0.28f, 0f, 0.26f, 1f)

    fun dialog(activity: Activity, theme: Int = android.R.style.Theme_Material_NoActionBar) =
        ComponentDialog(activity, theme).apply {
            syncDialogPrivacy(activity, window)
            setOnShowListener { syncDialogPrivacy(activity, window) }
        }

    fun syncDialogPrivacy(activity: Activity, window: Window?, incognito: Boolean = false) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val secure = incognito || activity.window.attributes.flags and flag != 0
        window?.setFlags(if (secure) flag else 0, flag)
        window?.let { coverUnfocusedWindow(activity, it, secure) }
    }

    // Some launchers render the live window while entering Recents, bypassing saved snapshots.
    fun coverUnfocusedWindow(activity: Activity, window: Window, enabled: Boolean) {
        val decor = window.peekDecorView() as? ViewGroup ?: return
        val existing = decor.getTag(R.id.aeri_private_window_cover) as? PrivateWindowCover
        if (enabled && existing == null) {
            val cover = PrivateWindowCover(activity, decor)
            decor.setTag(R.id.aeri_private_window_cover, cover)
            decor.viewTreeObserver.addOnWindowFocusChangeListener(cover)
            cover.onWindowFocusChanged(decor.hasWindowFocus())
        } else if (!enabled && existing != null) {
            decor.viewTreeObserver.removeOnWindowFocusChangeListener(existing)
            existing.remove()
            decor.setTag(R.id.aeri_private_window_cover, null)
        }
    }

    private class PrivateWindowCover(activity: Activity, private val decor: ViewGroup) :
        ViewTreeObserver.OnWindowFocusChangeListener {
        private val mask = View(activity).apply {
            setBackgroundColor(barSurface(activity, true))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }

        init {
            decor.addView(mask, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            if (!hasFocus) mask.bringToFront()
            mask.visibility = if (hasFocus) View.GONE else View.VISIBLE
        }

        fun remove() {
            decor.removeView(mask)
        }
    }

    enum class Icon(val drawableId: Int) {
        TABS(R.drawable.aeri_material_tabs),
        PLUS(R.drawable.aeri_material_plus),
        UP(R.drawable.aeri_material_up),
        DOWN(R.drawable.aeri_material_down),
        BACK(R.drawable.aeri_material_back),
        FORWARD(R.drawable.aeri_material_forward),
        LINK(R.drawable.aeri_material_link),
        RELOAD(R.drawable.aeri_material_reload),
        STOP(R.drawable.aeri_material_stop),
        BOLT(R.drawable.aeri_material_bolt),
        FIND(R.drawable.aeri_material_find),
        IMAGE(R.drawable.aeri_material_image),
        COPY(R.drawable.aeri_material_copy),
        SEARCH(R.drawable.aeri_material_search),
        SHARE(R.drawable.aeri_material_share),
        SHIELD(R.drawable.aeri_material_shield),
        GLOBE(R.drawable.aeri_material_globe),
        ZOOM(R.drawable.aeri_material_zoom),
        MINUS(R.drawable.aeri_material_minus),
        MORE(R.drawable.aeri_material_more),
        DESKTOP(R.drawable.aeri_material_desktop),
        SETTINGS(R.drawable.aeri_material_settings),
        PIN(R.drawable.aeri_material_pin),
        PIN_OUTLINE(R.drawable.aeri_material_pin_outline),
        BOOKMARK(R.drawable.aeri_material_bookmark),
        FOLDER(R.drawable.aeri_material_folder),
        BRIEFCASE(R.drawable.aeri_material_briefcase),
        FLIGHT(R.drawable.aeri_material_flight),
        MUSIC(R.drawable.aeri_material_music),
        SCHOOL(R.drawable.aeri_material_school),
        FOOD(R.drawable.aeri_material_restaurant),
        GAMES(R.drawable.aeri_material_sports_esports),
        FILM(R.drawable.aeri_material_movie),
        PETS(R.drawable.aeri_material_pets),
        SHOPPING(R.drawable.aeri_material_shopping_bag),
        CODE(R.drawable.aeri_material_code),
        FOLDER_OPEN(R.drawable.aeri_material_folder_open),
        FOLDER_SOLID(R.drawable.aeri_material_folder_solid),
        HOME(R.drawable.aeri_material_home),
        DOWNLOAD(R.drawable.aeri_material_download),
        DELETE(R.drawable.aeri_material_delete),
        CLOSE(R.drawable.aeri_material_close),
        CLOSE_ALL(R.drawable.aeri_material_close_all),
        HISTORY(R.drawable.aeri_material_history),
        EYES(R.drawable.aeri_material_eyes),
        EYES_FILLED(R.drawable.aeri_material_eyes_filled),
        LIST(R.drawable.aeri_material_list),
        SPARKLE(R.drawable.aeri_material_sparkle),
        CONVERSATIONS(R.drawable.aeri_material_conversations),
        CHECK(R.drawable.aeri_material_check),
        READER(R.drawable.aeri_material_reader),
        VOLUME_UP(R.drawable.aeri_material_volume_up),
        VOLUME_OFF(R.drawable.aeri_material_volume_off),
    }

    fun dp(context: Context, size: Int) =
        (context.resources.displayMetrics.density * size).roundToInt()

    fun color(context: Context, fallback: Int): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !AeriPreferences(context).wallpaperColors) {
            return fallback
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val role = when (fallback) {
                PRIVATE_SURFACE -> android.R.color.system_surface_dark
                SURFACE -> android.R.color.system_surface_container_dark
                GROUP -> android.R.color.system_surface_container_high_dark
                FIELD -> android.R.color.system_surface_container_highest_dark
                PILL, INDIGO -> android.R.color.system_secondary_container_dark
                ACCENT -> android.R.color.system_primary_dark
                ON_ACCENT -> android.R.color.system_on_primary_dark
                ON_PILL -> android.R.color.system_on_secondary_container_dark
                TEXT -> android.R.color.system_on_surface_dark
                MUTED -> android.R.color.system_on_surface_variant_dark
                PLUM -> android.R.color.system_primary_container_dark
                else -> return fallback
            }
            return context.getColor(role)
        }
        // Android 12 and 13 expose tonal ramps. Use neutral tones for the surface hierarchy.
        val neutral = context.getColor(android.R.color.system_neutral1_900)
        val raised = context.getColor(android.R.color.system_neutral1_800)
        return when (fallback) {
            PRIVATE_SURFACE -> neutral
            SURFACE -> ColorUtils.blendARGB(neutral, raised, 0.2f)
            GROUP -> ColorUtils.blendARGB(neutral, raised, 0.7f)
            FIELD -> ColorUtils.blendARGB(neutral, context.getColor(android.R.color.system_neutral1_700), 0.6f)
            PILL, INDIGO -> context.getColor(android.R.color.system_accent2_700)
            ACCENT -> context.getColor(android.R.color.system_accent1_200)
            ON_ACCENT -> context.getColor(android.R.color.system_accent1_800)
            ON_PILL -> context.getColor(android.R.color.system_accent2_100)
            TEXT -> context.getColor(android.R.color.system_neutral1_100)
            MUTED -> context.getColor(android.R.color.system_neutral2_200)
            PLUM -> context.getColor(android.R.color.system_accent1_700)
            else -> fallback
        }
    }

    fun accent(context: Context) = color(context, ACCENT)
    fun onAccent(context: Context) = color(context, ON_ACCENT)
    fun onPill(context: Context) = color(context, ON_PILL)

    fun barSurface(context: Context, incognito: Boolean): Int =
        if (incognito) INCOGNITO_SURFACE else color(context, SURFACE)

    fun barPill(context: Context, incognito: Boolean): Int =
        if (incognito) INCOGNITO_PILL else color(context, PILL)

    fun incognitoBackdrop() = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(INCOGNITO_SURFACE, INCOGNITO_BACKGROUND))

    class BrowsingModeMotion(private val render: (Float) -> Unit) {
        var progress = 0f
            private set
        private var animator: ValueAnimator? = null

        fun show(incognito: Boolean, animated: Boolean) {
            cancel()
            val target = if (incognito) 1f else 0f
            if (animated && progress != target && ValueAnimator.areAnimatorsEnabled()) {
                render(progress)
                animator = ValueAnimator.ofFloat(progress, target).apply {
                    duration = 300L
                    interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                    addUpdateListener {
                        progress = it.animatedValue as Float
                        render(progress)
                    }
                    start()
                }
            } else {
                progress = target
                render(target)
            }
        }

        fun cancel() {
            animator?.cancel()
            animator = null
        }
    }

    fun aiSurfaceTop(context: Context, summary: Boolean) =
        ColorUtils.blendARGB(color(context, PRIVATE_SURFACE), color(context, PLUM),
            if (summary) 0.34f else 0.15f)

    fun backdrop(context: Context): GradientDrawable {
        val plum = color(context, PLUM)
        val indigo = color(context, INDIGO)
        val base = color(context, PRIVATE_SURFACE)
        val stops = if (plum == PLUM && indigo == INDIGO) intArrayOf(plum, indigo)
            else intArrayOf(ColorUtils.blendARGB(base, plum, 0.70f), ColorUtils.blendARGB(base, indigo, 0.42f))
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, stops)
    }

    fun surface(context: Context, color: Int, radius: Int, topOnly: Boolean = false) =
        GradientDrawable().apply {
            setColor(AeriUi.color(context, color))
            val corner = dp(context, radius).toFloat()
            if (topOnly) {
                cornerRadii = floatArrayOf(corner, corner, corner, corner, 0f, 0f, 0f, 0f)
            } else {
                cornerRadius = corner
            }
        }

    fun ripple(context: Context, color: Int, radius: Int) = RippleDrawable(
        ColorStateList.valueOf(0x24ffffff),
        surface(context, color, radius),
        surface(context, Color.WHITE, radius),
    )

    fun icon(context: Context, icon: Icon, size: Int = 24): Drawable {
        val drawable = requireNotNull(context.getDrawable(icon.drawableId)).mutate().apply {
            setTint(color(context, TEXT))
        }
        if (size == 24) return drawable
        val pixels = dp(context, size)
        return LayerDrawable(arrayOf(drawable)).apply { setLayerSize(0, pixels, pixels) }
    }

    fun button(
        context: Context,
        icon: Icon,
        label: Int,
        color: Int = Color.TRANSPARENT,
        onClick: () -> Unit,
    ) = ImageButton(context).apply {
        setImageDrawable(icon(context, icon))
        if (color == PILL) imageTintList = ColorStateList.valueOf(onPill(context))
        contentDescription = context.getString(label)
        background = ripple(context, color, 26)
        isFocusable = true
        setPadding(0, 0, 0, 0)
        setOnClickWithHaptic { onClick() }
    }

    fun conversationsButton(context: Context, onClick: () -> Unit) =
        button(context, Icon.CONVERSATIONS, R.string.aeri_conversations, onClick = onClick).apply {
            tooltipText = contentDescription
        }

    fun text(context: Context, sp: Float, color: Int = TEXT) = TextView(context).apply {
        textSize = sp
        setTextColor(AeriUi.color(context, color))
        gravity = Gravity.CENTER_VERTICAL
    }

    fun radioButton(context: Context) = RadioButton(context).apply {
        // CompoundButton draws at the row edge regardless of its text padding.
        // Center the native indicator in the same 48dp slot on either end of a row.
        buttonDrawable?.let { indicator ->
            val inset = ((dp(context, TARGET) - indicator.intrinsicWidth) / 2).coerceAtLeast(0)
            buttonDrawable = InsetDrawable(indicator, inset, 0, inset, 0)
        }
    }

    fun libraryHeader(context: Context, title: TextView, back: View?, actions: List<View> = emptyList()) =
        LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val target = dp(context, TARGET)
            if (back != null) addView(back, LinearLayout.LayoutParams(target, MATCH_PARENT))
            title.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            title.textSize = 22f
            title.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            title.maxLines = 1
            title.ellipsize = TextUtils.TruncateAt.END
            ViewCompat.setAccessibilityHeading(title, true)
            addView(title, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply {
                marginStart = dp(context, if (back == null) 12 else 6)
                marginEnd = dp(context, 4)
            })
            actions.forEach { addView(it, LinearLayout.LayoutParams(target, MATCH_PARENT)) }
        }

    fun libraryHeaderParams(context: Context) = LinearLayout.LayoutParams(MATCH_PARENT, dp(context, 56)).apply {
        marginStart = dp(context, 8)
        marginEnd = dp(context, 8)
        topMargin = dp(context, 4)
        bottomMargin = dp(context, 8)
    }

    fun librarySearchField(context: Context, hint: Int) = EditText(context).apply {
        setHint(hint)
        setSingleLine()
        textSize = 16f
        setTextColor(color(context, TEXT))
        setHintTextColor(color(context, MUTED))
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        background = null
        setPaddingRelative(0, 0, dp(context, MARGIN), 0)
        textCursorDrawable = surface(context, MUTED, 1).apply { setSize(dp(context, 2), dp(context, 22)) }
    }

    fun librarySearchBar(context: Context, field: EditText) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = surface(context, GROUP, 24)
        val search = ImageView(context).apply {
            setImageDrawable(icon(context, Icon.SEARCH))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(search, LinearLayout.LayoutParams(dp(context, 24), dp(context, 24)).apply {
            marginStart = dp(context, 16)
            marginEnd = dp(context, GAP)
        })
        addView(field, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
    }

    fun styleMessageAction(action: TextView) {
        val context = action.context
        action.setTextColor(accent(context))
        action.textSize = 14f
        action.isAllCaps = false
        action.setPaddingRelative(dp(context, 12), 0, dp(context, 12), 0)
        action.background = ripple(context, Color.TRANSPARENT, 20)
    }

    fun setDictationAction(button: ImageButton, action: () -> Boolean) {
        button.setOnLongClickListener { action() }
        ViewCompat.replaceAccessibilityAction(
            button,
            AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
            button.context.getString(R.string.aeri_voice_search),
        ) { _, _ -> action() }
    }

    fun styleSwitch(context: Context, toggle: Switch) {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        toggle.thumbTintList = ColorStateList(states, intArrayOf(onAccent(context), color(context, MUTED)))
        toggle.trackTintList = ColorStateList(states, intArrayOf(accent(context), color(context, PRIVATE_SURFACE)))
        toggle.setOnClickWithHaptic {}
    }

    fun enable(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.alpha = if (enabled) 1f else 0.42f
    }

}

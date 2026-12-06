// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.ComponentDialog
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.chromium.chrome.browser.aeri.AeriUi.Icon
import org.chromium.chrome.browser.tab.Tab
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

/** Picks elements in the current document while keeping the selection controls outside the page. */
internal class AeriElementZap(
    private val activity: Activity,
    private val tab: Tab,
    private val site: AeriSitePolicy.Site,
    private val rules: AeriElementRules,
    private val host: AeriToolbar.OverviewActions,
    private val isCurrent: () -> Boolean,
    private val applyRules: () -> Unit,
    onClose: () -> Unit,
) {
    private val dialog = ComponentDialog(activity, android.R.style.Theme_Material_NoActionBar)
    private val origin = JSONObject.quote(site.origin.trimEnd('/'))
    private val token = JSONObject.quote(UUID.randomUUID().toString())
    private val root = FrameLayout(activity)
    private val outline = SelectionOutline()
    private val title = AeriUi.text(activity, 15f).apply {
        setText(R.string.aeri_zap_pick)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPaddingRelative(dp(14), dp(6), 0, dp(6))
    }
    private data class TemporaryHide(val id: Int, val label: String)

    private var selector: String? = null
    private var temporary = emptyList<TemporaryHide>()
    private var previewing = false
    private var safeTop = 0
    private var hiddenSheet: AeriModalSheet? = null
    private var pending = false
    private var hasTarget = false
    private val up = AeriUi.button(activity, Icon.UP, R.string.aeri_zap_parent) { select(parent = true) }
    private val undo = AeriUi.button(activity, Icon.BACK, R.string.aeri_zap_undo) { undoTemporary() }
    private val hidden = AeriUi.button(activity, Icon.LIST, R.string.aeri_zap_hidden_elements) { showHidden() }
    private val preview = action(R.string.aeri_zap_preview) { togglePreview() }
    private val once = action(R.string.aeri_zap_once) { apply(permanent = false) }
    private val always = action(R.string.aeri_zap_always) { apply(permanent = true) }
    private val controls = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        isClickable = true
        background = AeriUi.surface(activity, AeriUi.SURFACE, 24)
        elevation = dp(6).toFloat()
        setPadding(dp(8), dp(4), dp(8), dp(8))
        addView(dragHandle(), LinearLayout.LayoutParams(MATCH_PARENT, dp(32)))
        addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(up, target())
            addView(undo, target())
            addView(hidden, target())
            addView(AeriUi.button(activity, Icon.CLOSE, R.string.aeri_zap_close, onClick = ::dismiss), target())
        })
        addView(LinearLayout(activity).apply {
            addView(preview, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(once, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = dp(6) })
            if (!site.privateMode) {
                addView(always, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = dp(6) })
            }
        })
    }
    private var viewport = Rect()
    private val gestures = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onSingleTapUp(event: MotionEvent): Boolean {
            val bounds = host.liveBounds() ?: return false
            if (!bounds.contains(event.rawX.toInt(), event.rawY.toInt())) return false
            select(x = (event.rawX - bounds.left) / bounds.width(), y = (event.rawY - bounds.top) / bounds.height())
            return true
        }
    }).apply { setIsLongpressEnabled(false) }

    init {
        val touches = object : View(activity) {
            @SuppressLint("ClickableViewAccessibility") // Selection needs document coordinates, which a click cannot supply.
            override fun onTouchEvent(event: MotionEvent): Boolean {
                gestures.onTouchEvent(event)
                return true
            }
        }.apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        root.addView(touches, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(outline, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(controls, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            safeTop = bars.top + dp(12)
            val params = controls.layoutParams as FrameLayout.LayoutParams
            params.setMargins(bars.left + dp(12), 0, bars.right + dp(12), bars.bottom + dp(12))
            controls.layoutParams = params
            insets
        }
        controls.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            controls.translationY = controls.translationY.coerceIn(topPosition(), 0f)
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(root)
        dialog.setOnDismissListener {
            hiddenSheet?.dismiss(animate = false)
            host.evaluatePageScript(tab, wrapScript("""
                const state = globalThis.aeriElementZap;
                if (state?.token === $token) {
                    restorePreview(state);
                    delete globalThis.aeriElementZap;
                }
            """)) { _ -> }
            onClose()
        }
        updateControls()
    }

    @Suppress("DEPRECATION") // Keep the document visible around the picker on Android 14 and below.
    fun show(): Boolean {
        if (!isCurrent() || activity.isFinishing || activity.isDestroyed) return false
        val window = dialog.window ?: return false
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setWindowAnimations(0)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
        val underlying = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        val background = tab.backgroundColor
        dialog.show()
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = if (Color.alpha(background) == 255) {
                ColorUtils.calculateContrast(Color.BLACK, background) >= ColorUtils.calculateContrast(Color.WHITE, background)
            } else {
                underlying.isAppearanceLightStatusBars
            }
            isAppearanceLightNavigationBars = underlying.isAppearanceLightNavigationBars
        }
        ViewCompat.requestApplyInsets(root)
        refreshTemporary()
        return true
    }

    fun dismiss() = dialog.dismiss()

    private fun topPosition() = minOf(0f, safeTop - controls.top.toFloat())

    @SuppressLint("ClickableViewAccessibility") // Tapping the handle also moves the picker.
    private fun dragHandle(): View {
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        var startY = 0f
        var startTranslation = 0f
        var dragging = false
        return FrameLayout(activity).apply {
            contentDescription = activity.getString(R.string.aeri_zap_move)
            isFocusable = true
            addView(View(activity).apply {
                background = AeriUi.surface(activity, AeriUi.MUTED, 3)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(36), dp(4), Gravity.CENTER))
            setOnClickWithHaptic {
                val top = topPosition()
                val next = if (controls.translationY < top / 2f) 0f else top
                controls.animate().translationY(next).setDuration(180L).start()
            }
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        controls.animate().cancel()
                        startY = event.rawY
                        startTranslation = controls.translationY
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val offset = event.rawY - startY
                        if (abs(offset) > slop) dragging = true
                        if (dragging) controls.translationY = (startTranslation + offset).coerceIn(topPosition(), 0f)
                    }
                    MotionEvent.ACTION_UP -> if (!dragging) view.performClick()
                }
                true
            }
        }
    }

    private fun select(x: Float = 0f, y: Float = 0f, parent: Boolean = false) {
        if (pending || !isCurrent()) return
        viewport = host.liveBounds() ?: return
        pending = true
        updateControls()
        val source = if (parent) "state.node?.parentElement"
            else "document.elementFromPoint(v.offsetLeft + v.width * $x, v.offsetTop + v.height * $y)"
        runScript("""
            const v = window.visualViewport;
            if (!v || !v.width || !v.height) return null;
            const state = globalThis.aeriElementZap?.token === $token
                ? globalThis.aeriElementZap : (globalThis.aeriElementZap = {token: $token});
            const node = $source;
            restorePreview(state);
            if (!node?.style || node === document.body || node === document.documentElement) return null;
            state.node = node;
            const box = node.getBoundingClientRect();
            let path = '';
            for (let el = node; el && el !== document.documentElement; el = el.parentElement) {
                const name = CSS.escape(el.localName);
                const id = el.id && el.id.length <= 128 ? '#' + CSS.escape(el.id) : '';
                if (id && document.querySelectorAll(id).length === 1) {
                    path = id + (path ? ' > ' + path : '');
                    break;
                }
                const parent = el.parentElement;
                const classes = Array.from(el.classList).filter(c => c.length <= 80).slice(0, 3);
                const part = name + classes.map(c => '.' + CSS.escape(c)).join('');
                const tail = part + (path ? ' > ' + path : '');
                if (classes.length && document.querySelectorAll(tail).length === 1) {
                    path = tail;
                    break;
                }
                const siblings = parent ? Array.from(parent.children).filter(s => s.localName === el.localName) : [];
                const index = siblings.length > 1 ? ':nth-of-type(' + (siblings.indexOf(el) + 1) + ')' : '';
                path = part + index + (path ? ' > ' + path : '');
                if (path.length > 1024) { path = ''; break; }
            }
            return {
                selector: path && path.length <= 1024 ? path : null,
                parent: !!node.parentElement && node.parentElement !== document.body && node.parentElement !== document.documentElement,
                left: (box.left - v.offsetLeft) / v.width, top: (box.top - v.offsetTop) / v.height,
                right: (box.right - v.offsetLeft) / v.width, bottom: (box.bottom - v.offsetTop) / v.height
            };
        """) { value ->
            pending = false
            previewing = false
            val selection = try { JSONObject(value) } catch (_: JSONException) { null }
            if (selection != null) {
                selector = selection.optString("selector").takeIf { !selection.isNull("selector") && it.isNotBlank() }
                outline(selection)
                AeriUi.enable(up, selection.optBoolean("parent"))
                hasTarget = true
                title.setText(R.string.aeri_zap_selected)
            } else if (!parent) {
                clearSelection(R.string.aeri_zap_pick)
            } else {
                outline.reveal(hasTarget)
                title.setText(R.string.aeri_zap_selected)
            }
            updateControls()
        }
    }

    private fun outline(selection: JSONObject) {
        val current = host.liveBounds() ?: return
        if (current != viewport) return
        val origin = IntArray(2)
        root.getLocationOnScreen(origin)
        fun position(key: String, start: Int, size: Int): Int =
            start + (selection.optDouble(key, 0.0).coerceIn(0.0, 1.0) * size).roundToInt()
        val left = position("left", current.left, current.width())
        val top = position("top", current.top, current.height())
        val right = position("right", current.left, current.width())
        val bottom = position("bottom", current.top, current.height())
        outline.moveTo(RectF((left - origin[0]).toFloat(), (top - origin[1]).toFloat(),
            (right - origin[0]).toFloat(), (bottom - origin[1]).toFloat()))
    }

    /** Animate screen coordinates without changing the layout of the touch or control layers. */
    private inner class SelectionOutline : View(activity) {
        private val accent = AeriUi.accent(activity)
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorUtils.setAlphaComponent(accent, 48) }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val drawn = RectF()
        private val target = RectF()
        private var motion: ValueAnimator? = null
        private var opacity = 0f

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        fun moveTo(bounds: RectF) {
            target.set(bounds)
            if (opacity == 0f) {
                drawn.set(bounds)
                drawn.inset(minOf(dp(5).toFloat(), bounds.width() * .08f),
                    minOf(dp(5).toFloat(), bounds.height() * .08f))
            }
            reveal(true)
        }

        fun reveal(show: Boolean) {
            motion?.cancel()
            if (target.isEmpty) return
            val start = RectF(drawn)
            val end = RectF(target)
            val from = opacity
            val to = if (show) 1f else 0f
            if (!show) end.inset(minOf(dp(8).toFloat(), end.width() * .1f),
                minOf(dp(8).toFloat(), end.height() * .1f))
            if (!ValueAnimator.areAnimatorsEnabled() || (from == to && start == end)) {
                drawn.set(end)
                opacity = to
                invalidate()
                return
            }
            motion = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (show) 205L else 150L
                interpolator = AeriUi.sheetOpeningMotion()
                addUpdateListener {
                    val t = it.animatedFraction
                    drawn.set(start.left + (end.left - start.left) * t, start.top + (end.top - start.top) * t,
                        start.right + (end.right - start.right) * t, start.bottom + (end.bottom - start.bottom) * t)
                    opacity = from + (to - from) * t
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (opacity <= 0f || drawn.isEmpty) return
            val radius = dp(5).toFloat()
            fill.alpha = (48 * opacity).roundToInt()
            canvas.drawRoundRect(drawn, radius, radius, fill)
            edge.strokeWidth = dp(3).toFloat()
            edge.color = ColorUtils.setAlphaComponent(Color.BLACK, (140 * opacity).roundToInt())
            canvas.drawRoundRect(drawn, radius, radius, edge)
            edge.strokeWidth = dp(1).toFloat()
            edge.color = ColorUtils.setAlphaComponent(accent, (255 * opacity).roundToInt())
            canvas.drawRoundRect(drawn, radius, radius, edge)
        }

        override fun onDetachedFromWindow() {
            motion?.cancel()
            motion = null
            super.onDetachedFromWindow()
        }
    }

    private fun togglePreview(after: () -> Unit = {}) {
        if (pending || !hasTarget) return
        pending = true
        val showPreview = !previewing
        updateControls()
        runScript("""
            const state = globalThis.aeriElementZap;
            if (state?.token !== $token || !state.node?.isConnected) return false;
            if (!$showPreview) {
                restorePreview(state);
                return true;
            }
            restorePreview(state);
            const previous = displayState(state.node);
            const stop = () => restorePreview(state);
            previous.cancel = () => {
                document.removeEventListener('visibilitychange', stop);
                window.removeEventListener('pagehide', stop);
            };
            document.addEventListener('visibilitychange', stop);
            window.addEventListener('pagehide', stop);
            state.preview = previous;
            state.node.style.setProperty('display', 'none', 'important');
            return true;
        """) { value ->
            pending = false
            if (value == "true") {
                previewing = showPreview
                outline.reveal(!previewing)
                title.setText(if (previewing) R.string.aeri_zap_preview_active else R.string.aeri_zap_selected)
            } else {
                clearSelection(R.string.aeri_zap_pick)
            }
            updateControls()
            after()
        }
    }

    private fun apply(permanent: Boolean) {
        val selected = selector
        if (pending || !hasTarget || !isCurrent() || (permanent && selected == null)) return
        pending = true
        updateControls()
        val action = if (permanent && selected != null) {
            "const matches = document.querySelectorAll(${JSONObject.quote(selected)}); return matches.length === 1 && matches[0] === state.node;"
        } else {
            """
                const zaps = globalThis.aeriDocumentZaps ??= {nextId: 1, items: []};
                const previous = state.preview || displayState(state.node);
                previous.cancel?.();
                state.preview = null;
                state.node.style.setProperty('display', 'none', 'important');
                zaps.items.push({
                    node: previous.node, display: previous.display, priority: previous.priority,
                    id: zaps.nextId++, label: ${selected?.let(JSONObject::quote) ?: "state.node.localName"}
                });
                state.node = null;
                return temporaryItems();
            """
        }
        runScript("""
            const state = globalThis.aeriElementZap;
            if (state?.token !== $token || !state.node?.isConnected) {
                if (state?.token === $token) restorePreview(state);
                return false;
            }
            $action
        """) { value ->
            pending = false
            if (permanent && selected != null) {
                if (value == "true" && rules.save(site, selected)) {
                    applyRules()
                    pending = true
                    updateControls()
                    outline.reveal(false)
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        controls.animate().alpha(0f).translationY(controls.translationY + dp(12))
                            .setDuration(150L).withEndAction { dismiss() }.start()
                    } else dismiss()
                    return@runScript
                }
                if (value == "true") title.setText(R.string.aeri_zap_rules_full)
                else if (previewing) togglePreview()
                else clearSelection(R.string.aeri_zap_pick)
            } else {
                setTemporary(value)
                clearSelection(if (value.startsWith("[")) R.string.aeri_zap_hidden_once else R.string.aeri_zap_pick)
            }
            updateControls()
        }
    }

    private fun undoTemporary(id: Int? = temporary.lastOrNull()?.id) {
        if (pending || id == null) return
        pending = true
        updateControls()
        runScript("""
            const state = globalThis.aeriElementZap;
            if (state?.token === $token) restorePreview(state);
            const entries = globalThis.aeriDocumentZaps?.items || [];
            const index = entries.findIndex(item => item.id === $id);
            if (index !== -1) restoreDisplay(entries.splice(index, 1)[0]);
            return temporaryItems();
        """) { value ->
            pending = false
            setTemporary(value)
            clearSelection(R.string.aeri_zap_pick)
            updateControls()
            hiddenSheet?.let(::renderHidden)
        }
    }

    private fun setTemporary(value: String) {
        val entries = try { JSONArray(value) } catch (_: JSONException) { return }
        temporary = (0 until entries.length()).mapNotNull { index ->
            val entry = entries.optJSONObject(index) ?: return@mapNotNull null
            val id = entry.optInt("id")
            val label = entry.optString("label")
            if (id > 0 && label.isNotBlank()) TemporaryHide(id, label) else null
        }
    }

    private fun refreshTemporary(after: () -> Unit = {}) {
        runScript("return temporaryItems();") { value ->
            setTemporary(value)
            updateControls()
            after()
        }
    }

    private fun showHidden() {
        if (pending || hiddenSheet != null) return
        fun open() {
            refreshTemporary {
                if (hiddenSheet != null) return@refreshTemporary
                val sheet = AeriModalSheet(activity, R.string.aeri_zap_hidden_elements) { hiddenSheet = null }
                renderHidden(sheet)
                hiddenSheet = sheet
                if (!sheet.show()) hiddenSheet = null
            }
        }
        if (previewing) togglePreview(::open) else open()
    }

    private fun renderHidden(sheet: AeriModalSheet) {
        val body = sheet.body
        body.removeAllViews()
        body.setPadding(dp(16), dp(16), dp(16), dp(20))
        fun heading(label: Int) {
            body.addView(AeriUi.text(activity, 15f, AeriUi.MUTED).apply {
                setText(label)
                setPaddingRelative(dp(8), dp(12), 0, dp(6))
                ViewCompat.setAccessibilityHeading(this, true)
            })
        }
        fun row(label: String, description: Int, action: () -> Unit) {
            body.addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = AeriUi.surface(activity, AeriUi.GROUP, 14)
                setPaddingRelative(dp(12), 0, 0, 0)
                addView(AeriUi.text(activity, 15f).apply {
                    text = label
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(AeriUi.button(activity, Icon.RELOAD, description, onClick = action).apply {
                    contentDescription = activity.getString(description, label)
                }, target())
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(4) })
        }
        val saved = rules.selectors(site)
        if (saved.isEmpty() && temporary.isEmpty()) {
            heading(R.string.aeri_zap_no_rules)
            return
        }
        if (temporary.isNotEmpty()) {
            heading(R.string.aeri_zap_temporary_section)
            for (item in temporary.asReversed()) row(item.label, R.string.aeri_zap_restore_named) { undoTemporary(item.id) }
        }
        if (saved.isNotEmpty()) {
            heading(R.string.aeri_zap_saved_section)
            for (selector in saved) row(selector, R.string.aeri_zap_remove_named_rule) {
                if (isCurrent()) {
                    rules.remove(site, selector)
                    applyRules()
                    renderHidden(sheet)
                }
            }
        }
    }

    private fun clearSelection(message: Int) {
        hasTarget = false
        previewing = false
        selector = null
        outline.reveal(false)
        AeriUi.enable(up, false)
        title.setText(message)
    }

    private fun updateControls() {
        preview.setText(if (previewing) R.string.aeri_zap_show_element else R.string.aeri_zap_preview)
        AeriUi.enable(preview, !pending && hasTarget)
        AeriUi.enable(once, !pending && hasTarget)
        AeriUi.enable(always, !pending && hasTarget && selector != null)
        AeriUi.enable(undo, !pending && temporary.isNotEmpty())
        AeriUi.enable(hidden, !pending)
        if (!hasTarget) AeriUi.enable(up, false)
    }

    private fun runScript(script: String, after: (String) -> Unit) {
        host.evaluatePageScript(tab, wrapScript(script)) { value ->
            if (dialog.isShowing && isCurrent()) after(value ?: "null")
        }
    }

    private fun wrapScript(script: String) = """
        (() => {
            if (location.origin !== $origin) return null;
            const displayState = node => ({
                node,
                display: node.style.getPropertyValue('display'),
                priority: node.style.getPropertyPriority('display')
            });
            const restoreDisplay = ({node, display, priority}) => {
                if (display) node.style.setProperty('display', display, priority);
                else node.style.removeProperty('display');
            };
            const restorePreview = state => {
                if (!state.preview) return;
                state.preview.cancel?.();
                restoreDisplay(state.preview);
                state.preview = null;
            };
            const temporaryItems = () => {
                const zaps = globalThis.aeriDocumentZaps;
                if (!zaps) return [];
                zaps.items = zaps.items.filter(item => item.node.isConnected);
                return zaps.items.map(({id, label}) => ({id, label}));
            };
            $script
        })();
    """.trimIndent()

    private fun action(label: Int, click: () -> Unit) = AeriUi.text(activity, 14f).apply {
        setText(label)
        gravity = Gravity.CENTER
        minHeight = dp(AeriUi.TARGET)
        setPaddingRelative(dp(6), dp(6), dp(6), dp(6))
        background = AeriUi.ripple(activity, AeriUi.GROUP, 20)
        isFocusable = true
        setOnClickWithHaptic { click() }
    }

    private fun target() = LinearLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET))
    private fun dp(value: Int) = AeriUi.dp(activity, value)
}

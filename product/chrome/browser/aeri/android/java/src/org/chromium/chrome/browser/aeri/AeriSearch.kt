// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.chromium.base.Callback
import org.chromium.chrome.browser.aeri.AeriUi.Icon
import org.chromium.chrome.browser.aeri.BrowserController.BrowserMode
import org.chromium.url.GURL

/** A keyboard-aware input surface above the active Aeri screen. */
internal class AeriSearch(
    private val activity: Activity,
    initialText: String,
    initialMode: BrowserMode,
    private val actions: AeriToolbar.SearchActions,
    private val onModeChanged: (BrowserMode) -> Boolean,
    private val querySuggestions: (String, BrowserMode, List<AeriToolbar.Suggestion>, List<AeriToolbar.Suggestion>) ->
        List<AeriToolbar.Suggestion>,
    private val submit: (String, Long, Boolean, BrowserMode, (Boolean) -> Unit) -> Unit,
    private val research: ((String, (Boolean) -> Unit) -> Unit)?,
    private val onClosed: (AeriSearch) -> Unit,
) {
    private val shortcuts by lazy { AeriSearchShortcuts(activity).entries() }
    private fun shortcut(query: String) = if ('!' in query) AeriSearchShortcuts.resolve(query, shortcuts) else null
    private fun bangDraft() = AeriSearchShortcuts.draftPrefix(input.text)
    private fun isBangInput(query: String) = bangDraft() != null || shortcut(query) != null
    private fun matchingBangs(prefix: String) = shortcuts.filter { it.key.startsWith(prefix, ignoreCase = true) }

    private var mode = initialMode
    private var regularDraft = ""
    private var changingMode = false
    private val dialog = AeriUi.dialog(activity).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setOnDismissListener { finish() }
    }
    private val root: FrameLayout = object : FrameLayout(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            position.topMargin = sheetTop(MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }.apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { dismiss() }
    }
    private val scrim = View(activity).apply {
        setBackgroundColor(Color.BLACK)
        alpha = 0f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val privateBackdrop = View(activity).apply {
        background = AeriUi.incognitoBackdrop()
        alpha = 0f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val searchColor = AeriUi.color(activity, AeriUi.SURFACE)
    private val fieldColor = AeriUi.color(activity, AeriUi.FIELD)
    private val iconColor = AeriUi.color(activity, AeriUi.TEXT)
    private val sheetSurface = AeriUi.surface(activity, searchColor, AeriUi.SHEET_RADIUS, topOnly = true)
    private val fieldSurface = AeriUi.surface(activity, fieldColor, 28)
    private val sheet = View(activity).apply {
        background = sheetSurface
        alpha = 0f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val panel = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(AeriUi.MARGIN), dp(AeriUi.MARGIN), dp(AeriUi.MARGIN), dp(AeriUi.GAP))
        isClickable = true
        alpha = 0f
    }
    private val input = EditText(activity).apply {
        id = R.id.aeri_search_input
        background = null
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setSingleLine()
        textSize = 16f
        setTextColor(AeriUi.color(activity, AeriUi.TEXT))
        setHintTextColor(AeriUi.color(activity, AeriUi.MUTED))
        setHint(R.string.aeri_search_hint)
        setPadding(dp(23), dp(8), dp(4), dp(8))
        setText(initialText)
        selectAll()
    }
    private val field = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = fieldSurface
    }
    private val eyes = AeriUi.button(activity, Icon.EYES, R.string.aeri_enter_incognito, onClick = ::toggleMode)
    private val privateHint = AeriUi.text(activity, 16f, AeriUi.MUTED).apply {
        setText(R.string.aeri_search_incognito)
        gravity = Gravity.CENTER
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val results = Results()
    private val resultLayout = LinearLayoutManager(activity)
    private val scroll = RecyclerView(activity).apply {
        layoutManager = resultLayout
        adapter = results
        itemAnimator = null
        isVerticalScrollBarEnabled = false
    }
    private val resultArea = FrameLayout(activity).apply {
        addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(privateHint, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
    }
    private val modeMotion = AeriUi.BrowsingModeMotion(::renderModeFrame)
    private val position = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.TOP)
    private val suggestions = Runnable { requestSuggestions() }
    private var presentedQuery: String? = null
    private var previousCompletions = emptyList<AeriToolbar.Suggestion>()
    private var regularPins = emptyList<AeriToolbar.Suggestion>()
    private var recentHistory: List<AeriToolbar.Suggestion>? = null
    private var displayedSuggestions = emptyList<DisplaySuggestion>()
    private var hasHistory = false
    private var session: AeriToolbar.SuggestionSession? = null
    private var suggestionGeneration = 0
    private var closing = false
    var isSubmitting = false
        private set
    private var animator: ValueAnimator? = null
    private var progress = 0f
    private var backGestureActive = false
    private var backProgress = 0f
    private var backSlide = 0f
    private var showKeyboardOnOpen = true
    private var expansion = 0f
    private var expansionStart: Float? = null
    private var panelOffset = 0f
    private var imeOffset = 0f
    private var imeStartTop = 0f
    private var topInset = 0
    private val openMotion = AeriUi.sheetOpeningMotion()
    private val settleMotion = PathInterpolator(0.2f, 0f, 0f, 1f)

    init {
        val clearOrClose = AeriUi.button(activity, Icon.CLOSE, R.string.aeri_close_search) {
            if (input.length() == 0) dismiss()
            else {
                input.text.clear()
                input.requestFocus()
                setKeyboardVisible(true)
            }
        }
        field.apply {
            addView(input, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            if (initialMode == BrowserMode.INCOGNITO || actions.isIncognitoAvailable()) {
                addView(eyes, target())
            }
            addView(clearOrClose, target())
        }
        panel.addView(field, LinearLayout.LayoutParams(MATCH_PARENT, dp(54)))
        panel.addView(resultArea, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(12)
        })
        updateModeAppearance()
        input.setOnEditorActionListener { _, action, event ->
            if (action != EditorInfo.IME_ACTION_GO && event?.keyCode != KeyEvent.KEYCODE_ENTER) {
                return@setOnEditorActionListener false
            }
            if (event == null || event.action == KeyEvent.ACTION_UP) {
                val draft = bangDraft()
                if (draft == "") return@setOnEditorActionListener true
                val completion = draft?.let(::matchingBangs)?.singleOrNull()
                if (completion == null) {
                    navigate(input.text.toString(), event?.eventTime ?: SystemClock.uptimeMillis())
                } else {
                    completeBang(completion.key)
                }
            }
            true
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}

            override fun afterTextChanged(text: Editable?) {
                updateClearLabel(clearOrClose)
                if (closing || isSubmitting || changingMode) return
                val query = currentQuery()
                if (query.isEmpty()) previousCompletions = emptyList()
                if (query != presentedQuery || query.startsWith('!')) showLocalSuggestions(query)
                scroll.removeCallbacks(suggestions)
                scroll.postDelayed(suggestions, 100)
            }
        })
        updateClearLabel(clearOrClose)
        root.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(privateBackdrop, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(sheet, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(panel, position)
        panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyTranslation() }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val system = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val topChanged = topInset != system.top
            topInset = system.top
            // Android 10 resizes the window itself. Later versions report the IME occlusion.
            val bottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                maxOf(system.bottom, ime.bottom)
            } else if (visible) {
                0
            } else {
                system.bottom
            }
            if (topChanged || position.bottomMargin != bottom || position.leftMargin != system.left ||
                position.rightMargin != system.right
            ) {
                position.bottomMargin = bottom
                position.leftMargin = system.left
                position.rightMargin = system.right
                panel.layoutParams = position
            }
            insets
        }
        ViewCompat.setWindowInsetsAnimationCallback(root, object :
            WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_STOP) {
            override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) {
                    imeStartTop = panel.top + imeOffset
                }
            }

            override fun onProgress(
                insets: WindowInsetsCompat,
                runningAnimations: List<WindowInsetsAnimationCompat>,
            ): WindowInsetsCompat {
                val keyboard = runningAnimations.lastOrNull {
                    it.typeMask and WindowInsetsCompat.Type.ime() != 0
                }
                if (keyboard != null) {
                    // On short viewports the panel can move to keep its input above the IME.
                    imeOffset = (imeStartTop - panel.top) * (1f - keyboard.interpolatedFraction)
                    applyTranslation()
                }
                return insets
            }

            override fun onEnd(animation: WindowInsetsAnimationCompat) {
                if (animation.typeMask and WindowInsetsCompat.Type.ime() == 0) return
                imeOffset = 0f
                applyTranslation()
            }
        })
        dialog.setContentView(root)
        dialog.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                backGestureActive = !closing && !isSubmitting && !isKeyboardVisible() &&
                    ValueAnimator.areAnimatorsEnabled()
                if (backGestureActive) showKeyboardOnOpen = false
            }

            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (!backGestureActive) return
                backProgress = backEvent.progress
                applyTranslation()
                updateBackScrim()
            }

            override fun handleOnBackCancelled() {
                if (!backGestureActive) return
                backGestureActive = false
                val start = backProgress
                animate(170L, { fraction ->
                    backProgress = start * (1f - fraction)
                    applyTranslation()
                    updateBackScrim()
                }) {
                    if (progress < 1f) animatePanel(1f, 160L)
                }
            }

            override fun handleOnBackPressed() {
                if (closing || isSubmitting) return
                if (isKeyboardVisible()) {
                    setKeyboardVisible(false)
                } else {
                    dismiss()
                }
            }
        })
    }

    @Suppress("DEPRECATION") // Android 10 uses window resize to account for the keyboard.
    fun show(dictate: Boolean = false) {
        val window = dialog.window ?: return
        window.setBackgroundDrawable(AeriUi.surface(activity, Color.TRANSPARENT, 0))
        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setWindowAnimations(0)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        val adjustment = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        } else {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        window.setSoftInputMode(adjustment or WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED)
        input.requestFocus()
        dialog.show()
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.requestApplyInsets(root)
        startSuggestions()
        root.postOnAnimation {
            if (!dialog.isShowing || closing) return@postOnAnimation
            var keyboardPending = !dictate
            animate(AeriUi.SHEET_OPEN_DURATION_MS, { fraction ->
                renderPanelProgress(fraction)
                if (keyboardPending && fraction >= 0.55f) {
                    keyboardPending = false
                    if (showKeyboardOnOpen && !closing && !isSubmitting && dialog.isShowing) {
                        input.requestFocus()
                        setKeyboardVisible(true)
                    }
                }
            }, motion = openMotion)
            if (dictate) recognizeSpeech()
        }
    }

    private fun toggleMode() {
        if (closing || isSubmitting || backGestureActive) return
        val next = if (mode == BrowserMode.REGULAR) BrowserMode.INCOGNITO else BrowserMode.REGULAR
        if (!onModeChanged(next)) return
        scroll.removeCallbacks(suggestions)
        session?.close()
        session = null
        previousCompletions = emptyList()
        presentedQuery = null
        results.submitList(null)
        if (mode == BrowserMode.REGULAR) regularDraft = input.text.toString()
        mode = next
        changingMode = true
        input.setText(if (mode == BrowserMode.REGULAR) regularDraft else "")
        input.setSelection(input.length())
        changingMode = false
        updateModeAppearance(animated = true)
        startSuggestions()
    }

    private fun updateModeAppearance(animated: Boolean = false) {
        val privateSearch = mode == BrowserMode.INCOGNITO
        AeriUi.syncDialogPrivacy(activity, dialog.window, privateSearch)
        eyes.setImageDrawable(AeriUi.icon(activity, if (privateSearch) Icon.EYES_FILLED else Icon.EYES))
        eyes.contentDescription = activity.getString(
            if (privateSearch) R.string.aeri_exit_incognito else R.string.aeri_enter_incognito,
        )
        input.setHint(if (privateSearch) R.string.aeri_search_incognito_hint else R.string.aeri_search_hint)
        modeMotion.show(privateSearch, animated)
    }

    private fun renderModeFrame(fraction: Float) {
        val delta = if (mode == BrowserMode.INCOGNITO) 1f - fraction else -fraction
        privateBackdrop.alpha = fraction
        sheetSurface.setColor(ColorUtils.blendARGB(searchColor, AeriUi.INCOGNITO_SURFACE, fraction))
        fieldSurface.setColor(ColorUtils.blendARGB(fieldColor, AeriUi.INCOGNITO_FIELD, fraction))
        eyes.imageTintList = ColorStateList.valueOf(ColorUtils.blendARGB(iconColor, AeriUi.INCOGNITO_ICON, fraction))
        resultArea.translationY = dp(14) * delta
        resultArea.alpha = 1f - 0.45f * kotlin.math.abs(delta)
    }

    private fun startSuggestions() {
        val generation = ++suggestionGeneration
        fun active() = generation == suggestionGeneration && dialog.isShowing && !closing && !isSubmitting
        session = actions.createSuggestions(mode) { query, autocomplete, history, isFinal ->
            if (active() && currentQuery() == query && !isBangInput(query)) {
                if (query.isEmpty()) {
                    recentHistory = history
                    showRecentHistory()
                    return@createSuggestions
                }
                val completions = autocomplete.filter { it.isQuery && !it.value.equals(query, ignoreCase = true) }
                val refreshing = query.isNotEmpty() && !isFinal && completions.isEmpty()
                if (!refreshing) previousCompletions = completions
                renderSuggestions(query, querySuggestions(query, mode, autocomplete, history),
                    if (refreshing) previousCompletions else emptyList())
            }
        }
        if (mode != BrowserMode.INCOGNITO) {
            actions.loadPins(Callback { saved ->
                if (!active()) return@Callback
                regularPins = AeriPreferences(activity).orderedPins(saved)
                if (currentQuery().isEmpty()) submitRows(showSections = true)
            })
        }
        showLocalSuggestions(currentQuery())
        requestSuggestions()
    }

    fun dismiss(animate: Boolean = true) {
        if (!animate || !dialog.isShowing || !ValueAnimator.areAnimatorsEnabled()) {
            dialog.dismiss()
            return
        }
        if (closing || isSubmitting) return
        closing = true
        backGestureActive = false
        setKeyboardVisible(false)
        val start = backProgress
        val travel = (root.height - panel.top).coerceAtLeast(0) + dp(24)
        val scrimStart = scrim.alpha
        animate(220L, { fraction ->
            backProgress = start + (1f - start) * fraction
            backSlide = travel * fraction
            applyTranslation()
            scrim.alpha = scrimStart * (1f - fraction)
        }) { dialog.dismiss() }
    }

    private fun animatePanel(to: Float, time: Long, completion: () -> Unit = {}) {
        val start = progress
        animate(time, { fraction ->
            renderPanelProgress(start + (to - start) * fraction)
        }, completion = completion)
    }

    private fun renderPanelProgress(value: Float) {
        progress = value
        panelOffset = (1f - value) * dp(90)
        panel.alpha = value
        sheet.alpha = value
        updateBackScrim()
        applyTranslation()
    }

    private fun animate(
        time: Long,
        frame: (Float) -> Unit,
        motion: PathInterpolator = settleMotion,
        completion: () -> Unit = {},
    ) {
        animator?.removeAllListeners()
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (ValueAnimator.areAnimatorsEnabled()) time else 0
            interpolator = motion
            addUpdateListener { frame(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = completion()
            })
        }
        animator?.start()
    }

    private fun applyTranslation() {
        val panelTranslation = panelOffset + imeOffset
        val top = expansionStart ?: (panel.top + panelTranslation).coerceAtLeast(0f)
        val sheetTop = top * (1f - expansion)
        val travel = dp(34) * backProgress + backSlide
        val scale = 1f - 0.06f * backProgress
        panel.pivotX = panel.width / 2f
        panel.pivotY = root.height.toFloat() - panel.top - panelTranslation
        panel.scaleX = scale
        panel.scaleY = scale
        panel.translationY = (if (isSubmitting) sheetTop - panel.top else panelTranslation) + travel
        sheet.pivotX = sheet.width / 2f
        sheet.pivotY = root.height - sheetTop
        sheet.scaleX = scale
        sheet.scaleY = scale
        sheet.translationY = sheetTop + travel
    }

    private fun updateBackScrim() {
        scrim.alpha = progress * 0.34f * (1f - 0.25f * backProgress)
    }

    private fun isKeyboardVisible() =
        ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    private fun setKeyboardVisible(visible: Boolean) {
        val window = dialog.window ?: return
        val controller = WindowCompat.getInsetsController(window, input)
        if (visible) controller.show(WindowInsetsCompat.Type.ime())
        else controller.hide(WindowInsetsCompat.Type.ime())
    }

    private fun sheetTop(height: Int): Int {
        // The sheet is anchored in window coordinates. The list uses the space below the field.
        val fullHeight = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) height
            else maxOf(height, activity.window.decorView.height)
        return (fullHeight * 0.30f).toInt().coerceIn(
            topInset, (height - position.bottomMargin - dp(110)).coerceAtLeast(topInset),
        )
    }

    private fun finish() {
        modeMotion.cancel()
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
        scroll.removeCallbacks(suggestions)
        session?.close()
        session = null
        onClosed(this)
    }

    private fun recognizeSpeech() {
        val started = actions.recognizeSpeech(Callback { spoken ->
            if (!dialog.isShowing || closing || isSubmitting || mode == BrowserMode.INCOGNITO) return@Callback
            if (!spoken.isNullOrBlank()) {
                input.setText(spoken)
                input.setSelection(input.length())
            }
            input.requestFocus()
            input.post { setKeyboardVisible(true) }
        })
        if (!started) setKeyboardVisible(true)
    }

    private fun navigate(value: String, eventTime: Long, pinned: Boolean = false) {
        val query = value.trim()
        if (query.isEmpty()) return
        val destination = shortcut(query)?.url ?: query
        transitionToPage { complete -> submit(destination, eventTime, pinned, mode, complete) }
    }

    private fun transitionToPage(open: ((Boolean) -> Unit) -> Unit) {
        if (closing || isSubmitting || backGestureActive) return
        expansionStart = (panel.top + panelOffset + imeOffset).coerceAtLeast(0f)
        isSubmitting = true
        backProgress = 0f
        panelOffset = 0f
        val contentAlpha = panel.alpha
        val surfaceAlpha = sheet.alpha
        setKeyboardVisible(false)
        animate(220L, { fraction ->
            // Fade the suggestions while they move with the expanding sheet.
            expansion = fraction
            panel.alpha = contentAlpha * (1f - fraction / 0.86f).coerceAtLeast(0f)
            sheet.alpha = surfaceAlpha + (1f - surfaceAlpha) * fraction
            applyTranslation()
        }) {
            // Run navigation after the sheet has covered the old page and the carousel.
            root.postOnAnimation {
                if (!dialog.isShowing) return@postOnAnimation
                open { accepted ->
                    if (dialog.isShowing) completeNavigation(accepted)
                }
            }
        }
    }

    private fun completeNavigation(accepted: Boolean) {
        if (accepted) {
            val scrimAlpha = scrim.alpha
            animate(170L, { fraction ->
                sheet.alpha = 1f - fraction
                scrim.alpha = scrimAlpha * (1f - fraction)
            }) { dialog.dismiss() }
        } else {
            expansionStart = null
            animate(180L, { fraction ->
                expansion = 1f - fraction
                panel.alpha = fraction
                applyTranslation()
            }) {
                isSubmitting = false
                input.error = activity.getString(R.string.aeri_address_unavailable)
                input.requestFocus()
                setKeyboardVisible(true)
            }
        }
    }

    private fun currentQuery() = input.text.toString().trim()

    @SuppressLint("SetTextI18n") // Bang commands use a fixed syntax in every locale.
    private fun completeBang(key: String) {
        val prefix = bangDraft() ?: return
        if (closing || isSubmitting || !key.startsWith(prefix, ignoreCase = true)) return
        input.setText("!$key ")
        input.setSelection(input.length())
        input.requestFocus()
        setKeyboardVisible(true)
    }

    private fun updateClearLabel(button: View) {
        button.contentDescription = activity.getString(
            if (input.length() == 0) R.string.aeri_close_search else R.string.aeri_clear_search,
        )
    }

    private fun requestSuggestions() {
        if (closing || isSubmitting) return
        val query = currentQuery()
        // The text watcher already rendered local matches, including bang completions.
        if (!isBangInput(query)) session?.update(query)
    }

    private fun showRecentHistory() {
        val history = if (mode == BrowserMode.REGULAR) recentHistory else emptyList()
        val rows = history?.let { querySuggestions("", mode, emptyList(), it) }.orEmpty()
        renderSuggestions("", rows, emptyList(), historyAvailable = history == null || history.isNotEmpty())
    }

    private fun showLocalSuggestions(query: String) {
        if (query.isEmpty()) {
            showRecentHistory()
            return
        }
        val draft = bangDraft()
        if (draft != null) {
            val matches = matchingBangs(draft).map { shortcut ->
                val label = "!${shortcut.key} · ${shortcut.destination.host}"
                AeriToolbar.Suggestion(label, shortcut.key, null, true)
            }
            if (matches.isNotEmpty() || draft.isEmpty()) {
                renderSuggestions(query, matches, emptyList(), completesBang = true)
            } else {
                renderSuggestions(query, querySuggestions(query, mode, emptyList(), emptyList()), emptyList())
            }
            return
        }
        val match = shortcut(query)
        if (match != null) {
            val label = if (match.query.isEmpty()) {
                match.shortcut.destination.host
            } else {
                activity.getString(R.string.aeri_bang_result, match.shortcut.destination.host, match.query)
            }
            renderSuggestions(query, listOf(AeriToolbar.Suggestion(label, match.url, null, false)), emptyList())
        } else {
            renderSuggestions(query, querySuggestions(query, mode, emptyList(), emptyList()), previousCompletions)
        }
    }

    private fun renderSuggestions(
        query: String,
        matches: List<AeriToolbar.Suggestion>,
        refreshing: List<AeriToolbar.Suggestion>,
        historyAvailable: Boolean = false,
        completesBang: Boolean = false,
    ) {
        if (presentedQuery != query) {
            presentedQuery = query
            resultLayout.scrollToPositionWithOffset(0, 0)
        }
        val rows = matches.map { match ->
            val prefix = if (match.isQuery && match.label.startsWith(query, ignoreCase = true)) {
                query.length
            } else {
                match.label.length
            }
            DisplaySuggestion(match, prefix, refreshing = false, completesBang = completesBang)
        }.toMutableList()
        if (refreshing.isNotEmpty()) {
            val liveValues = matches.mapTo(HashSet(), AeriToolbar.Suggestion::value)
            rows.addAll(minOf(1, rows.size), refreshing.filterNot { it.value in liveValues }.map {
                DisplaySuggestion(it, it.label.length, refreshing = true)
            })
        }
        displayedSuggestions = rows
        hasHistory = historyAvailable
        submitRows(showSections = query.isEmpty())
    }

    private fun submitRows(showSections: Boolean) {
        privateHint.visibility = if (showSections && mode == BrowserMode.INCOGNITO) View.VISIBLE else View.GONE
        val query = currentQuery()
        val pins = if (mode == BrowserMode.REGULAR) regularPins else emptyList()
        results.submitList(buildList {
            if (showSections && pins.isNotEmpty()) add(PinnedSection(pins))
            val rows = if (showSections && pins.isNotEmpty()) {
                val pinnedUrls = pins.mapTo(HashSet(), AeriToolbar.Suggestion::value)
                displayedSuggestions.filterNot { it.match.value in pinnedUrls }
            } else displayedSuggestions
            if (showSections && hasHistory && (rows.isNotEmpty() || recentHistory == null)) add(HistoryHeading)
            if (research != null && !showSections && mode == BrowserMode.REGULAR &&
                !isBangInput(query) && !query.startsWith("https://") && !query.startsWith("http://")
            ) add(ResearchAction)
            addAll(rows)
        })
    }

    private sealed interface SearchRow
    private data class PinnedSection(val items: List<AeriToolbar.Suggestion>) : SearchRow
    private object HistoryHeading : SearchRow
    private object ResearchAction : SearchRow

    private data class DisplaySuggestion(
        val match: AeriToolbar.Suggestion,
        val prefix: Int,
        val refreshing: Boolean,
        val completesBang: Boolean = false,
    ) : SearchRow

    private inner class Results : ListAdapter<SearchRow, RecyclerView.ViewHolder>(
        object : DiffUtil.ItemCallback<SearchRow>() {
            override fun areItemsTheSame(old: SearchRow, new: SearchRow) = when {
                old is DisplaySuggestion && new is DisplaySuggestion ->
                    old.completesBang == new.completesBang && old.match.value == new.match.value
                else -> old.javaClass == new.javaClass
            }

            override fun areContentsTheSame(old: SearchRow, new: SearchRow) = old == new
        },
    ) {
        override fun getItemViewType(position: Int) = when (getItem(position)) {
            is PinnedSection -> R.id.aeri_search_pinned
            HistoryHeading -> R.id.aeri_search_history
            ResearchAction -> 1
            is DisplaySuggestion -> 0
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                R.id.aeri_search_pinned -> PinnedRow(LinearLayout(activity))
                R.id.aeri_search_history -> object : RecyclerView.ViewHolder(
                    heading(R.string.aeri_history).apply { id = R.id.aeri_search_history },
                ) {}
                1 -> object : RecyclerView.ViewHolder(researchRow()) {}
                else -> ResultRow(LinearLayout(activity))
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = getItem(position)) {
                is PinnedSection -> (holder as PinnedRow).bind(item.items)
                is DisplaySuggestion -> (holder as ResultRow).bind(item)
                HistoryHeading, ResearchAction -> Unit
            }
        }
    }

    private fun researchRow() = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(AeriUi.TARGET)
        setPaddingRelative(dp(9), 0, dp(9), 0)
        layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        background = AeriUi.ripple(activity, AeriUi.GROUP, 16)
        isFocusable = true
        addView(ImageView(activity).apply {
            setImageDrawable(AeriUi.icon(activity, Icon.FIND))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(AeriUi.GAP) })
        addView(AeriUi.text(activity, 15f).apply { setText(R.string.aeri_search_for_me) })
        setOnClickWithHaptic {
            val query = currentQuery()
            val startResearch = research
            if (query.isNotBlank() && !isBangInput(query) && mode == BrowserMode.REGULAR && startResearch != null) {
                transitionToPage { complete -> startResearch(query.take(300), complete) }
            }
        }
    }

    private fun heading(label: Int) = AeriUi.text(activity, 13f, AeriUi.MUTED).apply {
        setText(label)
        setPadding(0, dp(10), 0, dp(10))
        ViewCompat.setAccessibilityHeading(this, true)
    }

    private inner class PinnedRow(row: LinearLayout) : RecyclerView.ViewHolder(row) {
        private val tiles = PinnedTiles()

        init {
            row.id = R.id.aeri_search_pinned
            row.orientation = LinearLayout.VERTICAL
            row.layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            row.addView(heading(R.string.aeri_pinned), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            row.addView(RecyclerView(activity).apply {
                layoutManager = LinearLayoutManager(activity, RecyclerView.HORIZONTAL, false)
                adapter = tiles
                itemAnimator = null
                overScrollMode = View.OVER_SCROLL_NEVER
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(88)).apply { bottomMargin = dp(AeriUi.GAP) })
        }

        fun bind(items: List<AeriToolbar.Suggestion>) = tiles.submitList(items)
    }

    private inner class PinnedTiles : ListAdapter<AeriToolbar.Suggestion, PinTile>(
        object : DiffUtil.ItemCallback<AeriToolbar.Suggestion>() {
            override fun areItemsTheSame(old: AeriToolbar.Suggestion, new: AeriToolbar.Suggestion) =
                old.value == new.value

            override fun areContentsTheSame(old: AeriToolbar.Suggestion, new: AeriToolbar.Suggestion) =
                old == new
        },
    ) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = PinTile(LinearLayout(activity))
        override fun onBindViewHolder(holder: PinTile, position: Int) = holder.bind(getItem(position))
    }

    private inner class PinTile(private val tile: LinearLayout) : RecyclerView.ViewHolder(tile) {
        private val icon = SuggestionIcon(28)
        private val title = AeriUi.text(activity, 12f).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        init {
            tile.orientation = LinearLayout.VERTICAL
            tile.gravity = Gravity.CENTER
            tile.layoutParams = RecyclerView.LayoutParams(dp(88), MATCH_PARENT).apply {
                marginEnd = dp(AeriUi.GAP)
            }
            tile.setPadding(dp(8), dp(6), dp(8), dp(6))
            tile.background = AeriUi.ripple(activity, AeriUi.GROUP, 16)
            tile.isFocusable = true
            tile.addView(icon, LinearLayout.LayoutParams(dp(28), dp(28)))
            tile.addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(8)
            })
        }

        fun bind(pin: AeriToolbar.Suggestion) {
            icon.bind(pin)
            title.text = pin.label
            tile.contentDescription = pin.label
            tile.setOnClickWithHaptic { navigate(pin.value, SystemClock.uptimeMillis(), pinned = true) }
        }
    }

    private inner class ResultRow(private val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        private val icon = SuggestionIcon(22)
        private val label = AeriUi.text(activity, 15f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(8), dp(10), dp(8))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        init {
            row.gravity = Gravity.CENTER_VERTICAL
            row.minimumHeight = dp(54)
            row.layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            row.addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                marginStart = dp(9)
                marginEnd = dp(9)
            })
            row.addView(label, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.background = AeriUi.ripple(activity, Color.TRANSPARENT, 0)
            row.isFocusable = true
        }

        fun bind(suggestion: DisplaySuggestion) {
            val (match, prefix, refreshing) = suggestion
            label.text = if (prefix in 1 until match.label.length) {
                SpannableString(match.label).apply {
                    setSpan(ForegroundColorSpan(AeriUi.color(activity, AeriUi.MUTED)),
                        prefix, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            } else {
                match.label
            }
            row.contentDescription = match.label
            row.alpha = if (refreshing) 0.55f else 1f
            row.isEnabled = !refreshing
            row.isFocusable = !refreshing
            icon.bind(match)
            row.setOnClickWithHaptic {
                if (suggestion.completesBang) completeBang(match.value)
                else navigate(match.value, SystemClock.uptimeMillis())
            }
        }
    }

    private inner class SuggestionIcon(private val size: Int) : ImageView(activity) {
        private var iconBinding = 0

        init {
            scaleType = ScaleType.CENTER_INSIDE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun bind(match: AeriToolbar.Suggestion) {
            val binding = ++iconBinding
            if (match.icon != null) {
                showFavicon(match.icon)
            } else {
                imageTintList = ColorStateList.valueOf(AeriUi.color(activity, AeriUi.MUTED))
                setImageDrawable(AeriUi.icon(activity, if (match.isQuery) Icon.SEARCH else Icon.GLOBE))
                if (!match.isQuery) {
                    session?.loadFavicon(GURL(match.value), dp(size), Runnable {}, Callback { bitmap ->
                        if (binding == iconBinding && dialog.isShowing) showFavicon(bitmap)
                    })
                }
            }
        }

        private fun showFavicon(bitmap: Bitmap) {
            imageTintList = null
            setImageBitmap(bitmap)
        }
    }

    private fun target() = LinearLayout.LayoutParams(dp(AeriUi.TARGET), MATCH_PARENT)
    private fun dp(value: Int) = AeriUi.dp(activity, value)
}

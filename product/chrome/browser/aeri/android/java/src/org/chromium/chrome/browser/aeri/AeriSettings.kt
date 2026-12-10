// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.animation.ValueAnimator
import android.app.Activity
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.ActivityNotFoundException
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.view.animation.AnimationUtils
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.chromium.base.version_info.VersionInfo
import org.chromium.base.Callback
import org.chromium.chrome.browser.aeri.AeriUi.Icon
import org.chromium.url.GURL
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.text.DateFormat
import java.text.Normalizer
import java.util.Date
import java.util.Locale

/** Full-height settings and library surfaces above the tab carousel. */
internal class AeriSettings(
    private val activity: Activity,
    private val preferences: AeriPreferences,
    private val actions: AeriSettingsActions,
    private val searchActions: AeriToolbar.SearchActions,
    private val openPage: (String) -> Unit,
    private val onTabRestored: () -> Unit,
    private val openDownloads: () -> Unit,
    private val showUpdate: (AeriUpdates.Release?, AeriUpdateDownload.Pending?) -> Unit,
    private val onAppearanceChanged: () -> Unit,
    private val onBarBehaviorChanged: () -> Unit,
    private val onHiddenElementsChanged: () -> Unit,
    private val isChatGptSignedIn: () -> Boolean,
    private val chatGptAccountLabel: () -> String?,
    private val onChatGptAccountAction: (signedIn: Boolean, refresh: () -> Unit) -> Unit,
    private val onClosed: () -> Unit,
    private val onAiPreferenceChanged: () -> Unit = {},
    private val showConversationHistory: Boolean = true,
    private val conversationAction: (AeriAiHistory.Item) -> Int? = { null },
    private val openConversation: (AeriAiHistory.Talk) -> Boolean = { false },
) {
    enum class Screen(val title: Int) {
        SETTINGS(R.string.aeri_settings), BOTTOM_BAR(R.string.aeri_bottom_bar),
        ENGINES(R.string.aeri_search_engine), HISTORY(R.string.aeri_history),
        SHORTCUTS(R.string.aeri_search_shortcuts), SHORTCUT_EDIT(R.string.aeri_edit_search_shortcut),
        READ_LATER(R.string.aeri_read_later),
        CONVERSATIONS(R.string.aeri_conversations), TRANSCRIPT(R.string.aeri_conversation),
        RECENTLY_CLOSED(R.string.aeri_recently_closed),
        PINS(R.string.aeri_manage_pins), ABOUT(R.string.aeri_about), BLOCKING(R.string.aeri_content_blocking),
        PIN_EDIT(R.string.aeri_edit_pin), BACKUP(R.string.aeri_backup_restore),
        SETUP(R.string.aeri_setup_title),
        AI(R.string.aeri_ai_settings), CHAT_MODEL(R.string.aeri_chat_model),
        UNAVAILABLE(R.string.aeri_internal_page_unavailable),
        HIDDEN_ELEMENTS(R.string.aeri_zap_hidden_elements),
    }

    private enum class SetupStep(val title: Int, val subtitle: Int) {
        WELCOME(R.string.aeri_setup_welcome, R.string.aeri_setup_welcome_detail),
        APPEARANCE(R.string.aeri_setup_appearance, R.string.aeri_setup_appearance_detail),
        SEARCH(R.string.aeri_setup_search, R.string.aeri_setup_search_detail),
        READY(R.string.aeri_setup_ready, R.string.aeri_setup_ready_detail),
    }

    private var step = SetupStep.WELCOME
    private var bodyScroll: ScrollView? = null

    fun setupStepForRestore(): Int? = step.ordinal.takeIf { Screen.SETUP in screens }

    private val dialog = AeriUi.dialog(activity).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
    }
    private val root = FrameLayout(activity)
    private var page = column()
    private val dateTime = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    private val screens = ArrayDeque<Screen>()
    private var history: AeriSettingsActions.History? = null
    private var recentlyClosed: AeriSettingsActions.RecentlyClosed? = null
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var aboutJob: Job? = null
    private var updateJob: Job? = null
    private var aiStatusJob: Job? = null
    private var modelLabels: Pair<String, Map<String, String>>? = null
    private var conversationJob: Job? = null
    private var selectedConversation = ""
    private var conversationQuery = ""
    private var conversationListOffset = 0
    private var buildId: String? = null
    private val shortcuts by lazy { AeriSearchShortcuts(activity) }
    private var editingShortcut: AeriSearchShortcuts.Shortcut? = null
    private var settingsQuery = ""
    private var shortcutsQuery = ""
    private var editingPin: AeriToolbar.Suggestion? = null
    private var pinsMessage: String? = null
    private var libraryMenu: AeriModalSheet? = null
    private var choosingFile = false
    private var backupMessage: Int? = null
    private var includeSites = false
    private var stopObservingBlocking: (() -> Unit)? = null
    private var generation = 0

    init {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            root.setPadding(safe.left, safe.top, safe.right, maxOf(safe.bottom, ime.bottom))
            insets
        }
        dialog.setContentView(root)
        dialog.setOnDismissListener {
            libraryMenu?.dismiss(animate = false)
            stopHistory()
            stopRecentlyClosed()
            work.cancel()
            stopObservingBlocking?.invoke()
            finishTransition()
            onClosed()
        }
        dialog.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })
    }

    @Suppress("DEPRECATION") // Older releases use the window's bar colors.
    fun show(screen: Screen, savedSetupStep: Int? = null) {
        step = savedSetupStep?.let { SetupStep.entries.getOrNull(it) } ?: SetupStep.WELCOME
        val window = dialog.window ?: return
        window.setBackgroundDrawable(AeriUi.surface(activity, Color.TRANSPARENT, 0))
        window.setWindowAnimations(R.style.AeriLibraryWindowAnimation)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        dialog.show()
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        open(screen)
        ViewCompat.requestApplyInsets(root)
    }

    fun dismiss() = dialog.dismiss()

    private fun open(screen: Screen) {
        if (screen == Screen.SETUP) {
            if (screens.isNotEmpty()) step = SetupStep.WELCOME
            preferences.saveSetupStep(step.ordinal)
        }
        when (screens.lastOrNull()) {
            Screen.SETTINGS, Screen.HISTORY, Screen.CONVERSATIONS -> hideSettingsKeyboard()
            else -> Unit
        }
        if (screen == Screen.CONVERSATIONS) {
            conversationListOffset = 0
            conversationQuery = ""
        }
        val direction = if (screens.isEmpty()) 0 else 1
        screens.addLast(screen)
        render(direction)
    }

    private fun back() {
        if (screens.lastOrNull() == Screen.SETUP) {
            if (step == SetupStep.WELCOME) finishSetup() else moveSetup(-1)
        } else if (screens.size <= 1) {
            dismiss()
        } else {
            screens.removeLast()
            render(-1)
        }
    }

    private fun moveSetup(direction: Int) {
        val next = SetupStep.entries.getOrNull(step.ordinal + direction) ?: return
        step = next
        preferences.saveSetupStep(step.ordinal)
        render(direction)
    }

    private fun finishSetup(startBrowsing: Boolean = false) {
        preferences.completeSetup()
        if (startBrowsing || screens.size == 1) {
            dismiss()
        } else {
            screens.removeLast()
            render(-1)
        }
    }

    private fun stopHistory() {
        history?.close()
        history = null
    }

    private var outgoing: View? = null

    private fun finishTransition() {
        outgoing?.let { previous ->
            previous.animate().cancel()
            root.removeView(previous)
        }
        outgoing = null
        page.animate().cancel()
        page.translationX = 0f
        page.alpha = 1f
    }

    private fun render(direction: Int = 0) {
        stopHistory()
        stopRecentlyClosed()
        aboutJob?.cancel()
        aboutJob = null
        updateJob?.cancel()
        updateJob = null
        aiStatusJob?.cancel()
        aiStatusJob = null
        conversationJob?.cancel()
        conversationJob = null
        stopObservingBlocking?.invoke()
        stopObservingBlocking = null
        finishTransition()
        val token = ++generation
        val screen = screens.last()
        val scrollPosition = bodyScroll?.scrollY?.takeIf { direction == 0 && screen == Screen.SETUP } ?: 0
        root.setBackgroundColor(color(AeriUi.SURFACE))
        val previous = page.takeIf { it.parent === root }
        page = column().apply {
            setBackgroundColor(color(AeriUi.SURFACE))
            isFocusableInTouchMode = true
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(page, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val body = column().apply { setPadding(dp(AeriUi.MARGIN), 0, dp(AeriUi.MARGIN), dp(24)) }
        val historyMenu = if (screen == Screen.CONVERSATIONS && showConversationHistory) {
            AeriUi.button(activity, Icon.MORE, R.string.aeri_conversations_options) {
                showConversationMenu(body, token)
            }.apply { visibility = View.GONE }
        } else null
        if (screen == Screen.SETUP) {
            page.addView(setupHeader())
        } else {
            val title = AeriUi.text(activity, 16f).apply { setText(screen.title) }
            val back = AeriUi.button(activity, Icon.BACK, R.string.aeri_go_back_settings, onClick = ::back)
            page.addView(AeriUi.libraryHeader(activity, title, back, listOfNotNull(historyMenu)), AeriUi.libraryHeaderParams(activity))
        }
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(body, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        bodyScroll = scroll
        page.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        when (screen) {
            Screen.SETTINGS -> settings(body, scroll, token)
            Screen.SETUP -> setup(body, token)
            Screen.BACKUP -> backup(body, token)
            Screen.BOTTOM_BAR -> bottomBar(body)
            Screen.ENGINES -> engines(body, token)
            Screen.SHORTCUTS -> searchShortcuts(body)
            Screen.SHORTCUT_EDIT -> editSearchShortcut(body)
            Screen.HISTORY -> historyPage(body, scroll, token)
            Screen.CONVERSATIONS -> historyMenu?.let { conversations(body, scroll, token, it) }
            Screen.TRANSCRIPT -> conversation(body, token)
            Screen.READ_LATER -> readLater(body, scroll)
            Screen.RECENTLY_CLOSED -> recentlyClosedPage(body, token)
            Screen.PINS -> pins(body, token)
            Screen.PIN_EDIT -> editPin(body, token)
            Screen.ABOUT -> about(body, token)
            Screen.BLOCKING -> blocking(body)
            Screen.HIDDEN_ELEMENTS -> hiddenElements(body)
            Screen.AI -> aiSettings(body, token)
            Screen.CHAT_MODEL -> chatModelPicker(body, token)
            Screen.UNAVAILABLE -> body.addView(message(activity.getString(R.string.aeri_internal_page_unavailable_detail)))
        }
        if (scrollPosition > 0) scroll.post { scroll.scrollTo(0, scrollPosition) }
        page.requestFocus()
        if (previous == null) return
        if (direction == 0 || !ValueAnimator.areAnimatorsEnabled()) {
            root.removeView(previous)
            return
        }
        val sign = if (root.layoutDirection == View.LAYOUT_DIRECTION_RTL) -direction else direction
        val distance = dp(38).toFloat() * sign
        val interpolator = AnimationUtils.loadInterpolator(activity, android.R.interpolator.fast_out_slow_in)
        outgoing = previous
        previous.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        previous.animate().translationX(-distance * 0.45f).alpha(0f)
            .setDuration(210L).setInterpolator(interpolator).withEndAction {
                if (outgoing === previous) {
                    root.removeView(previous)
                    outgoing = null
                }
            }.start()
        page.translationX = distance
        page.alpha = 0f
        page.animate().translationX(0f).alpha(1f).setDuration(245L).setInterpolator(interpolator).start()
    }

    private fun settings(body: LinearLayout, scroll: ScrollView, token: Int) {
        val appearanceTitle = sectionTitle(R.string.aeri_appearance)
        body.addView(appearanceTitle)
        val appearance = group(body)
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val switch = Switch(activity).apply {
            contentDescription = activity.getString(R.string.aeri_wallpaper_colors)
            isChecked = preferences.wallpaperColors && supported
            isEnabled = supported
            AeriUi.styleSwitch(activity, this)
            setOnCheckedChangeListener { _, checked ->
                preferences.wallpaperColors = checked
                onAppearanceChanged()
                render()
            }
        }
        preference(appearance, R.string.aeri_wallpaper_colors, icon = Icon.SETTINGS,
            summary = activity.getString(if (supported) R.string.aeri_wallpaper_colors_detail else
                R.string.aeri_wallpaper_colors_unavailable), actionView = switch,
            click = if (supported) ({ switch.isChecked = !switch.isChecked }) else null)
        preference(appearance, R.string.aeri_bottom_bar, icon = Icon.TABS,
            summary = activity.getString(R.string.aeri_bar_summary, activity.getString(preferences.barStyle.label),
                activity.getString(preferences.barVisibility.label))) { open(Screen.BOTTOM_BAR) }
        addLanguage(appearance)
        val hideToasts = preferenceSwitch(R.string.aeri_hide_optional_toasts, preferences.hideOptionalToasts) {
            preferences.hideOptionalToasts = it
        }
        preference(appearance, R.string.aeri_hide_optional_toasts, icon = Icon.LIST,
            summary = activity.getString(R.string.aeri_hide_optional_toasts_detail), actionView = hideToasts) {
            hideToasts.isChecked = !hideToasts.isChecked
        }

        val browsingTitle = sectionTitle(R.string.aeri_browsing)
        body.addView(browsingTitle)
        val browsing = group(body)
        addSearchEngine(browsing, token)
        preference(browsing, R.string.aeri_search_shortcuts, Icon.SEARCH) { open(Screen.SHORTCUTS) }
        val externalPasskeys = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        preference(browsing, R.string.aeri_passkeys, Icon.SHIELD,
            summary = activity.getString(if (externalPasskeys)
                R.string.aeri_passkeys_detail else R.string.aeri_passkeys_unsupported),
            click = if (externalPasskeys) ({
                try {
                    activity.startActivity(Intent(Settings.ACTION_CREDENTIAL_PROVIDER))
                } catch (_: ActivityNotFoundException) {
                    activity.startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }) else null)
        val blocker = AeriAdBlock.get(activity)
        val blockingSummary = preference(browsing, R.string.aeri_content_blocking, icon = Icon.SHIELD,
            summary = blocker.summary(activity)) { open(Screen.BLOCKING) }
        stopObservingBlocking = blocker.observe { blockingSummary.text = blocker.summary(activity) }
        preference(browsing, R.string.aeri_ai_settings, icon = Icon.FIND) { open(Screen.AI) }
        preference(browsing, R.string.aeri_history, icon = Icon.HISTORY) { open(Screen.HISTORY) }
        preference(browsing, R.string.aeri_downloads, icon = Icon.DOWNLOAD) { openDownloads() }
        preference(browsing, R.string.aeri_manage_pins, icon = Icon.PIN) {
            pinsMessage = null
            open(Screen.PINS)
        }
        val library = group(body)
        preference(library, R.string.aeri_backup_restore, Icon.DOWNLOAD) { open(Screen.BACKUP) }
        preference(library, R.string.aeri_setup_title, Icon.SETTINGS) { open(Screen.SETUP) }
        preference(library, R.string.aeri_about, icon = Icon.GLOBE) { open(Screen.ABOUT) }
        addSettingsSearch(body, scroll, listOf(appearance, browsing, library), appearanceTitle, browsingTitle)
    }

    private fun addSettingsSearch(
        body: LinearLayout,
        scroll: ScrollView,
        groups: List<LinearLayout>,
        appearanceTitle: View,
        browsingTitle: View,
    ) {
        val field = AeriUi.librarySearchField(activity, R.string.aeri_search_settings).apply {
            setText(settingsQuery)
            setSelection(length())
        }
        val searchBar = AeriUi.librarySearchBar(activity, field)
        val clear = AeriUi.button(activity, Icon.CLOSE, R.string.aeri_clear_search) { field.text.clear() }
        searchBar.addView(clear, LinearLayout.LayoutParams(dp(AeriUi.TARGET), MATCH_PARENT))
        page.addView(searchBar, page.indexOfChild(scroll),
            LinearLayout.LayoutParams(MATCH_PARENT, dp(52)).apply {
                marginStart = dp(AeriUi.MARGIN)
                marginEnd = dp(AeriUi.MARGIN)
                bottomMargin = dp(12)
            })
        val empty = message(R.string.aeri_no_settings_results)
        body.addView(empty)
        val aliases = mapOf(
            R.string.aeri_bottom_bar to listOf(R.string.aeri_bar_floating, R.string.aeri_bar_classic,
                R.string.aeri_site_bar_always, R.string.aeri_site_bar_collapse),
            R.string.aeri_ai_settings to listOf(R.string.aeri_summarize, R.string.aeri_search_for_me,
                R.string.aeri_ai_download_model, R.string.aeri_ai_provider, R.string.aeri_ai_chatgpt, R.string.aeri_chat_model,
                R.string.aeri_chat_review_requests,
                R.string.aeri_conversations),
            R.string.aeri_content_blocking to listOf(R.string.aeri_site_cookies,
                R.string.aeri_site_block_cookie_notices, R.string.aeri_filters_ublock,
                R.string.aeri_zap_hidden_elements),
            R.string.aeri_downloads to listOf(R.string.aeri_download_location,
                R.string.aeri_ask_download_location, R.string.aeri_auto_open_download_pdf),
            R.string.aeri_search_shortcuts to listOf(R.string.aeri_bang_keyword, R.string.aeri_bang_search_alias),
        )
        val marks = Regex("\\p{M}+")
        fun normalize(text: String) = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(marks, "")
        val indexedLabels = mutableMapOf<Int, String>()
        val matchingRows = mutableListOf<View>()
        fun showMatching() {
            clear.visibility = if (settingsQuery.isEmpty()) View.GONE else View.VISIBLE
            matchingRows.clear()
            val words = normalize(settingsQuery.trim()).split(Regex("\\s+")).filter(String::isNotEmpty)
            val visibleGroups = groups.map { group ->
                var hadRow = false
                for (index in 0 until group.childCount) {
                    val row = group.getChildAt(index)
                    val label = row.tag as? Int ?: continue
                    val searchable = indexedLabels.getOrPut(label) {
                        normalize((listOf(label) + aliases[label].orEmpty())
                            .joinToString(" ") { activity.getString(it) })
                    }
                    val matches = words.all { it in searchable }
                    if (matches) matchingRows.add(row)
                    row.visibility = if (matches) View.VISIBLE else View.GONE
                    if (index > 0) group.getChildAt(index - 1).visibility =
                        if (matches && hadRow) View.VISIBLE else View.GONE
                    hadRow = hadRow || matches
                }
                group.visibility = if (hadRow) View.VISIBLE else View.GONE
                hadRow
            }
            appearanceTitle.visibility = if (visibleGroups.first()) View.VISIBLE else View.GONE
            browsingTitle.visibility = if (visibleGroups.drop(1).any { it }) View.VISIBLE else View.GONE
            empty.visibility = if (visibleGroups.none { it }) View.VISIBLE else View.GONE
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: Editable?) {
                settingsQuery = text?.toString().orEmpty()
                scroll.scrollTo(0, 0)
                showMatching()
            }
        })
        field.setOnEditorActionListener { _, action, event ->
            if (action != EditorInfo.IME_ACTION_SEARCH && event?.keyCode != KeyEvent.KEYCODE_ENTER) {
                return@setOnEditorActionListener false
            }
            if (event == null || event.action == KeyEvent.ACTION_UP) {
                hideSettingsKeyboard()
                val match = matchingRows.singleOrNull() as? LinearLayout
                if (settingsQuery.isNotBlank() && match != null &&
                    match.getChildAt(match.childCount - 1) !is Switch
                ) match.performClick()
            }
            true
        }
        showMatching()
    }

    private fun searchShortcuts(body: LinearLayout) {
        body.addView(message(R.string.aeri_bang_help))
        actionButton(body, R.string.aeri_add_search_shortcut) {
            editingShortcut = null
            open(Screen.SHORTCUT_EDIT)
        }
        val saved = shortcuts.entries()
        if (saved.isEmpty()) {
            body.addView(message(R.string.aeri_no_search_shortcuts))
        } else {
            val filter = AeriUi.librarySearchField(activity, R.string.aeri_search_shortcuts_hint).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setText(shortcutsQuery)
            }
            body.addView(AeriUi.librarySearchBar(activity, filter),
                LinearLayout.LayoutParams(MATCH_PARENT, dp(52)).apply { topMargin = dp(12) })
            val list = group(body)
            (list.layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
            val empty = message(R.string.aeri_no_matching_shortcuts)
            body.addView(empty)
            val searchable = saved.map { shortcut ->
                val host = shortcut.destination.host
                addRow(list, Icon.SEARCH, "!${shortcut.key}", host, null) {
                    editingShortcut = shortcut
                    open(Screen.SHORTCUT_EDIT)
                }
                "!${shortcut.key} $host"
            }
            fun applyFilter() {
                val query = filter.text.toString()
                shortcutsQuery = query
                val terms = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
                var previousMatch = false
                searchable.forEachIndexed { index, text ->
                    val matching = terms.all { text.contains(it, ignoreCase = true) }
                    list.getChildAt(index * 2).visibility = if (matching) View.VISIBLE else View.GONE
                    if (index > 0) list.getChildAt(index * 2 - 1).visibility =
                        if (matching && previousMatch) View.VISIBLE else View.GONE
                    previousMatch = previousMatch || matching
                }
                list.visibility = if (previousMatch) View.VISIBLE else View.GONE
                empty.visibility = if (previousMatch) View.GONE else View.VISIBLE
            }
            filter.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = applyFilter()
                override fun afterTextChanged(text: Editable?) = Unit
            })
            applyFilter()
        }
        actionButton(body, R.string.aeri_restore_search_shortcuts) {
            confirm(activity.getString(R.string.aeri_restore_bangs_confirmation), R.string.aeri_restore_search_shortcuts) {
                shortcuts.reset()
                render()
            }
        }
    }

    private fun editSearchShortcut(body: LinearLayout) {
        val current = editingShortcut
        body.addView(sectionTitle(R.string.aeri_bang_keyword))
        val key = AeriUi.librarySearchField(activity, R.string.aeri_bang_keyword_hint).apply {
            setText(current?.key?.let { "!$it" })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        body.addView(AeriUi.librarySearchBar(activity, key), LinearLayout.LayoutParams(MATCH_PARENT, dp(52)))
        body.addView(sectionTitle(R.string.aeri_bang_template).apply { setPadding(dp(8), dp(14), dp(8), dp(8)) })
        val template = AeriUi.librarySearchField(activity, R.string.aeri_bang_template_hint).apply {
            setText(current?.template)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        body.addView(AeriUi.librarySearchBar(activity, template), LinearLayout.LayoutParams(MATCH_PARENT, dp(52)))
        body.addView(message(R.string.aeri_bang_template_help))
        fun saveShortcut() {
            val keyword = AeriSearchShortcuts.keyword(key.text.toString())
            val other = shortcuts.entries().filterNot { it.key == current?.key }
            if (keyword == null || other.any { it.key == keyword }) {
                key.requestFocus()
                key.error = activity.getString(
                    if (keyword == null) R.string.aeri_invalid_bang_keyword else R.string.aeri_duplicate_search_shortcut,
                )
                return
            }
            val edited = AeriSearchShortcuts.create(keyword, template.text.toString())
            if (edited == null) {
                template.requestFocus()
                template.error = activity.getString(R.string.aeri_invalid_search_shortcut)
                return
            }
            shortcuts.store(other + edited)
            hideSettingsKeyboard()
            back()
        }
        key.setOnEditorActionListener { _, action, event ->
            if (action != EditorInfo.IME_ACTION_NEXT && event?.keyCode != KeyEvent.KEYCODE_ENTER) {
                return@setOnEditorActionListener false
            }
            if (event == null || event.action == KeyEvent.ACTION_UP) template.requestFocus()
            true
        }
        template.setOnEditorActionListener { _, action, event ->
            if (action != EditorInfo.IME_ACTION_DONE && event?.keyCode != KeyEvent.KEYCODE_ENTER) {
                return@setOnEditorActionListener false
            }
            if (event == null || event.action == KeyEvent.ACTION_UP) saveShortcut()
            true
        }
        actionButton(body, R.string.aeri_save_search_shortcut, ::saveShortcut)
        if (current != null) actionButton(body, R.string.aeri_remove_search_shortcut) {
            shortcuts.store(shortcuts.entries().filterNot { it.key == current.key })
            hideSettingsKeyboard()
            back()
        }
    }

    private fun hideSettingsKeyboard() {
        dialog.window?.let { WindowCompat.getInsetsController(it, root).hide(WindowInsetsCompat.Type.ime()) }
    }

    private fun addLanguage(parent: LinearLayout) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            preference(parent, R.string.aeri_app_language, Icon.GLOBE) {
                activity.startActivity(Intent(Settings.ACTION_APP_LOCALE_SETTINGS,
                    Uri.fromParts("package", activity.packageName, null)))
            }
        }
    }

    private fun addSearchEngine(parent: LinearLayout, token: Int) {
        val summary = preference(parent, R.string.aeri_search_engine, Icon.SEARCH,
            summary = activity.getString(R.string.aeri_loading)) { open(Screen.ENGINES) }
        actions.loadEngines(Callback { choices ->
            if (current(token)) summary.text = choices.options.firstOrNull { it.selected }?.name
        })
    }

    private fun setupHeader(): LinearLayout = column().apply {
        setPaddingRelative(dp(AeriUi.MARGIN), 0, dp(AeriUi.MARGIN), dp(12))
        addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            val back = AeriUi.button(activity, Icon.BACK, R.string.aeri_go_back_settings, onClick = ::back)
            if (step == SetupStep.WELCOME) back.visibility = View.INVISIBLE
            addView(back, LinearLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET)))
            addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(AeriUi.text(activity, 14f, AeriUi.MUTED).apply {
                setText(R.string.aeri_setup_skip)
                gravity = Gravity.CENTER
                minWidth = dp(72)
                setPaddingRelative(dp(12), 0, dp(12), 0)
                isFocusable = true
                background = AeriUi.ripple(activity, Color.TRANSPARENT, 18)
                setOnClickWithHaptic { finishSetup() }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(AeriUi.TARGET)))
        })
        addView(LinearLayout(activity).apply {
            val steps = SetupStep.entries.size
            contentDescription = activity.getString(R.string.aeri_setup_progress, step.ordinal + 1, steps)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            repeat(steps) { index ->
                addView(View(activity).apply {
                    val progress = when {
                        index == step.ordinal -> AeriUi.accent(activity)
                        index < step.ordinal -> color(AeriUi.PILL)
                        else -> color(AeriUi.GROUP)
                    }
                    background = AeriUi.surface(activity, progress, 4)
                }, LinearLayout.LayoutParams(0, dp(4), 1f).apply {
                    if (index > 0) marginStart = dp(6)
                })
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(4)).apply { topMargin = dp(10) })
    }

    private fun setup(body: LinearLayout, token: Int) {
        if (step == SetupStep.WELCOME) {
            body.addView(FrameLayout(activity).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
                    color(AeriUi.PLUM), color(AeriUi.INDIGO),
                )).apply { cornerRadius = dp(24).toFloat() }
                addView(ImageView(activity).apply {
                    setImageResource(R.drawable.aeri_launcher)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(dp(82), dp(82), Gravity.CENTER))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(142)).apply {
                topMargin = dp(4)
                bottomMargin = dp(2)
            })
        }
        body.addView(AeriUi.text(activity, 30f).apply {
            setText(step.title)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        body.addView(AeriUi.text(activity, 15f, AeriUi.MUTED).apply {
            setText(step.subtitle)
            setLineSpacing(dp(3).toFloat(), 1f)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(6)
            bottomMargin = dp(20)
        })

        when (step) {
            SetupStep.WELCOME -> {
                val choices = group(body)
                addLanguage(choices)
                preference(choices, R.string.aeri_restore_backup, Icon.HISTORY) { open(Screen.BACKUP) }
            }
            SetupStep.APPEARANCE -> {
                barPreview(body)
                body.addView(sectionTitle(R.string.aeri_theme))
                themeChoices(body)
                barChoices(body)
            }
            SetupStep.SEARCH -> {
                val filters = AeriAdBlock.get(activity)
                val block = preferenceSwitch(R.string.aeri_block_ads, filters.enabled, filters::setEnabled)
                preference(group(body), R.string.aeri_block_ads, Icon.SHIELD, actionView = block) {
                    block.toggle()
                }
                body.addView(sectionTitle(R.string.aeri_search_engine))
                val engineChoices = column()
                body.addView(engineChoices)
                engines(engineChoices, token)
            }
            SetupStep.READY -> {
                val roles = activity.getSystemService(RoleManager::class.java)
                val summary = group(body)
                val engine = preference(summary, R.string.aeri_search_engine, Icon.SEARCH,
                    summary = activity.getString(R.string.aeri_loading))
                actions.loadEngines(Callback { choices ->
                    if (current(token)) engine.text = choices.options.firstOrNull { it.selected }?.name
                })
                preference(summary, R.string.aeri_bottom_bar, Icon.TABS,
                    summary = activity.getString(preferences.barStyle.label))
                if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_BROWSER) &&
                    !roles.isRoleHeld(RoleManager.ROLE_BROWSER)) {
                    preference(group(body), R.string.aeri_set_default_browser, Icon.GLOBE) {
                        activity.startActivity(roles.createRequestRoleIntent(RoleManager.ROLE_BROWSER))
                    }
                }
            }
        }

        val last = step == SetupStep.READY
        val next = AeriUi.text(activity, 16f, AeriUi.onAccent(activity)).apply {
            setText(if (last) R.string.aeri_start_browsing else R.string.aeri_setup_continue)
            gravity = Gravity.CENTER
            minHeight = dp(52)
            setPaddingRelative(dp(16), dp(8), dp(16), dp(8))
            isFocusable = true
            background = AeriUi.ripple(activity, AeriUi.accent(activity), 26)
            setOnClickWithHaptic { if (last) finishSetup(startBrowsing = true) else moveSetup(1) }
        }
        page.addView(next, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(AeriUi.MARGIN)
            marginEnd = dp(AeriUi.MARGIN)
            topMargin = dp(8)
            bottomMargin = dp(AeriUi.GAP)
        })
    }

    private fun themeChoices(body: LinearLayout) {
        val choices = group(body)
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        for (wallpaper in listOf(false, true)) {
            val label = if (wallpaper) R.string.aeri_wallpaper_colors else R.string.aeri_theme_aeri
            radio(choices, activity.getString(label),
                (supported && preferences.wallpaperColors) == wallpaper, !wallpaper || supported) {
                if (preferences.wallpaperColors != wallpaper) {
                    preferences.wallpaperColors = wallpaper
                    onAppearanceChanged()
                    render()
                }
            }
        }
        if (!supported) body.addView(message(R.string.aeri_wallpaper_colors_unavailable))
    }

    private fun backup(body: LinearLayout, token: Int) {
        body.addView(message(R.string.aeri_backup_intro))
        val options = group(body)
        val include = preferenceSwitch(R.string.aeri_backup_sites, includeSites) { includeSites = it }
        preference(options, R.string.aeri_backup_sites, Icon.SHIELD, actionView = include) { include.toggle() }
        preference(options, R.string.aeri_export_backup, Icon.SHARE) { transferBackup(true, token) }
        preference(options, R.string.aeri_restore_backup, Icon.HISTORY) { transferBackup(false, token) }
        backupMessage?.let { body.addView(message(it).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }) }
    }

    private fun transferBackup(export: Boolean, token: Int) {
        if (choosingFile) return
        choosingFile = true
        fun finish(status: Int) {
            choosingFile = false
            if (!current(token)) return
            backupMessage = status
            render()
        }
        fun choose(data: AeriBackup.Data?) {
            if (!current(token)) {
                choosingFile = false
                return
            }
            val opened = actions.chooseFile(export, true, AeriSettingsActions.PinsFileResult { uri ->
                if (uri == null || !current(token)) {
                    choosingFile = false
                    return@PinsFileResult
                }
                work.launch {
                    val loaded = try {
                        withContext(Dispatchers.IO) {
                            if (data != null) {
                                AeriBackup.write(activity.contentResolver, uri, data)
                                null
                            } else AeriBackup.read(activity.contentResolver, uri)
                        }
                    } catch (_: IOException) {
                        finish(if (export) R.string.aeri_backup_export_failed else R.string.aeri_backup_import_failed)
                        return@launch
                    } catch (_: SecurityException) {
                        finish(if (export) R.string.aeri_backup_export_failed else R.string.aeri_backup_import_failed)
                        return@launch
                    } catch (_: JSONException) {
                        finish(R.string.aeri_backup_import_failed)
                        return@launch
                    } catch (_: IllegalArgumentException) {
                        finish(R.string.aeri_backup_import_failed)
                        return@launch
                    }
                    if (!current(token)) {
                        choosingFile = false
                        return@launch
                    }
                    if (loaded == null) {
                        finish(R.string.aeri_backup_exported)
                    } else {
                        choosingFile = false
                        val detail = activity.resources.getQuantityString(
                            if (loaded.overrides == null) R.plurals.aeri_backup_confirm
                            else R.plurals.aeri_backup_confirm_sites, loaded.pins.size, loaded.pins.size,
                        )
                        val prompt = loaded.library?.let {
                            val counts = activity.getString(R.string.aeri_backup_library_counts,
                                it.bookmarks.entries.count { entry -> entry.url != null },
                                it.bookmarks.entries.count { entry -> entry.isSpace } + 1,
                                it.bookmarks.entries.count { entry -> !entry.isSpace && entry.url == null },
                                it.reading.size)
                            "$detail\n\n$counts"
                        } ?: detail
                        confirm(prompt, R.string.aeri_restore_backup) { restoreBackup(loaded, token, ::finish) }
                    }
                }
            })
            if (!opened) finish(R.string.aeri_pins_picker_unavailable)
        }

        if (!export) {
            choose(null)
        } else {
            actions.loadEngines(Callback { engines ->
                if (!current(token)) {
                    choosingFile = false
                    return@Callback
                }
                val engine = engines.options.firstOrNull { it.selected }?.keyword.orEmpty()
                searchActions.loadPins(Callback { pins ->
                    if (current(token)) choose(AeriBackup.capture(activity, preferences, engine, pins, includeSites))
                    else choosingFile = false
                })
            })
        }
    }

    private fun restoreBackup(data: AeriBackup.Data, token: Int, finish: (Int) -> Unit) {
        choosingFile = true
        actions.loadEngines(Callback { engines ->
            if (!current(token)) {
                choosingFile = false
                return@Callback
            }
            searchActions.loadPins(Callback pins@{ saved ->
                if (!current(token)) {
                    choosingFile = false
                    return@pins
                }
                val library = try {
                    data.library?.mergeInto(AeriLibraryBackup.capture(activity))
                } catch (_: IllegalArgumentException) {
                    finish(R.string.aeri_backup_import_failed)
                    return@pins
                }
                val added = if (data.pins.isEmpty()) emptyList() else actions.importPins(data.pins)
                if (added == null) {
                    finish(R.string.aeri_backup_import_failed)
                    return@pins
                }
                val previous = preferences.orderedPins(saved).map { it.value }
                val available = (previous + added).toSet()
                preferences.pinOrder = (data.pins.map { it.url }.filter { it in available } + previous).distinct()
                val engineAvailable = !engines.managed && engines.options.any { it.keyword == data.engine }
                if (engineAvailable) actions.selectEngine(data.engine)
                data.restoreSettings(activity, preferences)
                onAiPreferenceChanged()
                library?.save(activity)
                onAppearanceChanged()
                finish(if (data.engine.isNotEmpty() && !engineAvailable &&
                    engines.options.none { it.selected && it.keyword == data.engine })
                    R.string.aeri_backup_restored_engine_skipped else R.string.aeri_backup_restored)
            })
        })
    }

    private fun aiSettings(body: LinearLayout, token: Int) {
        body.addView(sectionTitle(R.string.aeri_ai_provider))
        val providers = group(body)
        val selected = preferences.aiProvider
        for (provider in AeriPreferences.AiProvider.entries) {
            radio(providers, activity.getString(provider.label), selected == provider) {
                if (preferences.aiProvider != provider) {
                    preferences.aiProvider = provider
                    onAiPreferenceChanged()
                    render()
                }
            }
        }
        val external = selected == AeriPreferences.AiProvider.CHATGPT
        body.addView(message(if (external) R.string.aeri_ai_chatgpt_detail else R.string.aeri_ai_on_device_detail))
        val signedIn = isChatGptSignedIn()
        if (external || signedIn) {
            val account = group(body)
            preference(account,
                if (signedIn) R.string.aeri_chat_manage_account else R.string.aeri_ai_chatgpt_sign_in,
                icon = Icon.LINK, summary = if (signedIn) chatGptAccountLabel() else null) {
                onChatGptAccountAction(signedIn) { if (current(token)) render() }
            }
            val session = AeriChatAuth.sessionId(activity)
            val labels = modelLabels?.takeIf { it.first == session }?.second
            val model = preferences.chatModel
            val currentModel = if (model == null) activity.getString(R.string.aeri_chat_model_automatic)
                else labels?.get(model) ?: model
            preference(account, R.string.aeri_chat_model, Icon.SPARKLE, summary = currentModel) {
                open(Screen.CHAT_MODEL)
            }
            val review = preferenceSwitch(R.string.aeri_chat_review_requests, preferences.reviewChatRequests) {
                preferences.reviewChatRequests = it
            }
            preference(account, R.string.aeri_chat_review_requests, Icon.LIST,
                summary = activity.getString(R.string.aeri_chat_review_requests_detail), actionView = review) {
                review.toggle()
            }.apply { maxLines = 4 }
            if (signedIn) {
                preference(account, R.string.aeri_ai_chatgpt_usage, Icon.GLOBE) {
                    openSite("https://chatgpt.com/settings/usage")
                }
            }
        }
        val options = group(body)
        val summaries = preferenceSwitch(R.string.aeri_ai_summaries, preferences.summarizePages) {
            preferences.summarizePages = it
            onAiPreferenceChanged()
        }
        preference(options, R.string.aeri_ai_summaries, icon = Icon.LIST,
            summary = activity.getString(R.string.aeri_ai_summaries_detail), actionView = summaries) {
            summaries.toggle()
        }
        val research = preferenceSwitch(R.string.aeri_search_for_me, preferences.searchForMe) {
            preferences.searchForMe = it
            onAiPreferenceChanged()
        }
        preference(options, R.string.aeri_search_for_me, icon = Icon.SEARCH,
            summary = activity.getString(R.string.aeri_ai_research_detail), actionView = research) {
            research.toggle()
        }
        conversationsLink(body)
        if (external) return
        val model = group(body)
        val detail = preference(model, R.string.aeri_ai_model, icon = Icon.SPARKLE,
            summary = activity.getString(R.string.aeri_ai_checking_status)).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val commands = column()
        model.addView(commands)
        fun update(download: Boolean) {
            commands.removeAllViews()
            detail.setText(if (download) R.string.aeri_ai_downloading else R.string.aeri_ai_checking_status)
            aiStatusJob = work.launch {
                val status = if (download) AeriAi.downloadForSettings() else AeriAi.modelStatus()
                if (!current(token)) return@launch
                detail.setText(status)
                when (status) {
                    R.string.aeri_ai_model_ready -> Unit
                    R.string.aeri_ai_model_downloadable ->
                        preference(commands, R.string.aeri_ai_download_model, Icon.DOWNLOAD) { update(true) }
                    R.string.aeri_ai_download_failed ->
                        preference(commands, R.string.aeri_ai_retry_download, Icon.RELOAD) { update(true) }
                    else -> preference(commands, R.string.aeri_ai_check_again, Icon.RELOAD) { update(false) }
                }
            }
        }
        update(false)
    }

    private fun chatModelPicker(body: LinearLayout, token: Int) {
        val session = AeriChatAuth.sessionId(activity)
        if (session == null) {
            modelLabels = null
            body.addView(message(R.string.aeri_chat_model_sign_in))
            preference(group(body), R.string.aeri_ai_chatgpt_sign_in, Icon.LINK) {
                onChatGptAccountAction(false) { if (current(token)) render() }
            }
            return
        }
        body.addView(message(R.string.aeri_chat_models_loading).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        })
        aiStatusJob = work.launch {
            var error: Int? = null
            val models = try {
                withContext(Dispatchers.IO) { AeriChatClient.availableModels(activity, session) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = (failure as? AeriAi.Failure)?.label ?: R.string.aeri_chat_models_failed
                emptyList()
            }
            if (!current(token)) return@launch
            if (AeriChatAuth.sessionId(activity) != session) {
                render()
                return@launch
            }
            if (error == null) modelLabels = session to models.associate { it.slug to it.label }
            showModelChoices(body, token, session, models, error)
        }
    }

    private fun showModelChoices(
        body: LinearLayout, token: Int, session: String, models: List<AeriChatClient.Model>, error: Int?,
    ) {
        body.removeAllViews()
        val selected = preferences.chatModel
        fun choose(slug: String?) {
            if (!current(token)) return
            if (AeriChatAuth.sessionId(activity) != session) {
                render()
                return
            }
            if (preferences.chatModel == slug) return
            preferences.chatModel = slug
            showModelChoices(body, token, session, models, error)
        }
        val automatic = group(body)
        radio(automatic, activity.getString(R.string.aeri_chat_model_automatic), selected == null) { choose(null) }
        if (models.isNotEmpty()) {
            automatic.addView(AeriUi.text(activity, 14f, AeriUi.MUTED).apply {
                text = activity.getString(R.string.aeri_chat_model_current, AeriChatClient.automaticModel(models).label)
                setPaddingRelative(dp(48), 0, dp(16), dp(12))
            })
        }
        if (models.isEmpty()) {
            body.addView(message(error ?: R.string.aeri_chat_no_models))
            actionButton(body, R.string.aeri_ai_check_again) { if (current(token)) render() }
            return
        }
        body.addView(sectionTitle(R.string.aeri_chat_models_available))
        val options = group(body)
        if (selected != null && models.none { it.slug == selected }) {
            radio(options, selected, true, enabled = false) {}
            body.addView(message(R.string.aeri_chat_model_missing))
        }
        for (model in models) {
            radio(options, model.label, selected == model.slug) { choose(model.slug) }
        }
    }

    private fun blocking(body: LinearLayout) {
        val blocker = AeriAdBlock.get(activity)
        val overview = group(body)
        val master = preferenceSwitch(R.string.aeri_block_ads, blocker.enabled, blocker::setEnabled)
        val status = preference(overview, R.string.aeri_block_ads, icon = Icon.SHIELD,
            summary = blocker.summary(activity), actionView = master) { master.toggle() }
        val refreshStatus = preference(overview, R.string.aeri_filter_update, icon = Icon.RELOAD,
            summary = "", click = { blocker.refresh() })
        preference(overview, R.string.aeri_zap_hidden_elements, Icon.BOLT) { open(Screen.HIDDEN_ELEMENTS) }
        body.addView(message(R.string.aeri_filter_navigation_summary))

        body.addView(sectionTitle(R.string.aeri_filter_lists))
        val lists = group(body)
        for (list in AeriAdBlock.FilterList.entries) {
            val toggle = preferenceSwitch(list.title, blocker.isSelected(list)) { blocker.select(list, it) }
            preference(lists, list.title, icon = Icon.LIST, actionView = toggle) { toggle.toggle() }
        }
        stopObservingBlocking = blocker.observe {
            status.text = blocker.summary(activity)
            refreshStatus.visibility = if (blocker.updateFailed && !blocker.updating && blocker.rules > 0) {
                refreshStatus.setText(R.string.aeri_filter_partial_update)
                View.VISIBLE
            } else View.GONE
        }
    }

    private fun hiddenElements(body: LinearLayout) {
        body.removeAllViews()
        val store = AeriElementRules(activity)
        val sites = store.savedSites()
        if (sites.isEmpty()) {
            body.addView(message(R.string.aeri_zap_no_saved_sites))
            return
        }
        for ((site, selectors) in sites) {
            body.addView(AeriUi.text(activity, 14f, AeriUi.MUTED).apply {
                text = site.origin.trimEnd('/')
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPaddingRelative(dp(8), dp(8), 0, dp(6))
                ViewCompat.setAccessibilityHeading(this, true)
            })
            val list = group(body)
            for (selector in selectors) {
                val remove = AeriUi.button(activity, Icon.DELETE, R.string.aeri_zap_remove_rule) {
                    store.remove(site, selector)
                    onHiddenElementsChanged()
                    hiddenElements(body)
                }.apply {
                    contentDescription = activity.getString(R.string.aeri_zap_remove_named_rule, selector)
                }
                addRow(list, Icon.BOLT, selector, null, remove, click = null)
            }
        }
    }

    private fun preferenceSwitch(label: Int, checked: Boolean, changed: (Boolean) -> Unit) =
        Switch(activity).apply {
            contentDescription = activity.getString(label)
            isChecked = checked
            AeriUi.styleSwitch(activity, this)
            setOnCheckedChangeListener { _, value -> changed(value) }
        }

    private fun bottomBar(body: LinearLayout) {
        barPreview(body)
        barChoices(body)
    }

    private fun barPreview(body: LinearLayout) {
        val floating = preferences.barStyle == AeriPreferences.BarStyle.FLOATING
        val preview = LinearLayout(activity).apply {
            gravity = Gravity.CENTER
            setPaddingRelative(dp(12), 0, dp(12), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            background = AeriUi.surface(activity, if (floating) AeriUi.PRIVATE_SURFACE else AeriUi.GROUP, 18)
            fun tile(icon: Icon) = glyph(icon, 20).apply {
                if (floating || icon == Icon.PLUS) background = AeriUi.surface(activity, AeriUi.FIELD, 20)
            }
            addView(tile(Icon.TABS), LinearLayout.LayoutParams(dp(42), dp(38)))
            if (floating) {
                addView(AeriUi.text(activity, 14f).apply {
                    setText(R.string.aeri_bar_preview_address)
                    gravity = Gravity.CENTER
                    background = AeriUi.surface(activity, AeriUi.FIELD, 20)
                }, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                    marginStart = dp(8)
                    marginEnd = dp(8)
                })
                addView(tile(Icon.PLUS), LinearLayout.LayoutParams(dp(42), dp(38)))
            } else {
                addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(tile(Icon.PLUS), LinearLayout.LayoutParams(dp(72), dp(38)))
                addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(tile(Icon.UP), LinearLayout.LayoutParams(dp(42), dp(38)))
            }
        }
        body.addView(preview, LinearLayout.LayoutParams(MATCH_PARENT, dp(66)).apply {
            bottomMargin = dp(AeriUi.GAP)
        })
    }

    private fun barChoices(body: LinearLayout) {
        body.addView(sectionTitle(R.string.aeri_bar_style))
        val styles = group(body)
        for (style in AeriPreferences.BarStyle.entries) {
            radio(styles, activity.getString(style.label), preferences.barStyle == style) {
                if (preferences.barStyle != style) {
                    preferences.barStyle = style
                    onBarBehaviorChanged()
                    render()
                }
            }
        }

        body.addView(sectionTitle(R.string.aeri_bar_on_scroll))
        val options = group(body)
        for (visibility in AeriPreferences.BarVisibility.entries) {
            if (preferences.barStyle == AeriPreferences.BarStyle.CLASSIC &&
                visibility == AeriPreferences.BarVisibility.ADDRESS_PILL) continue
            radio(options, activity.getString(visibility.label), preferences.barVisibility == visibility) {
                if (preferences.barVisibility != visibility) {
                    preferences.barVisibility = visibility
                    onBarBehaviorChanged()
                    render()
                }
            }
        }
    }

    private fun engines(body: LinearLayout, token: Int) {
        body.addView(message(R.string.aeri_loading))
        actions.loadEngines(Callback { choices ->
            if (!current(token)) return@Callback
            body.removeAllViews()
            if (choices.managed) body.addView(message(R.string.aeri_managed_by_organization))
            val group = group(body)
            for (engine in choices.options) {
                radio(group, engine.name, engine.selected, !choices.managed) {
                    if (!engine.selected) {
                        actions.selectEngine(engine.keyword)
                        render()
                    }
                }
            }
        })
    }

    private fun historyPage(body: LinearLayout, scroll: ScrollView, token: Int) {
        val field = AeriUi.librarySearchField(activity, R.string.aeri_search_history_hint)
        val searchBar = AeriUi.librarySearchBar(activity, field)
        val wrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(AeriUi.MARGIN), 0, dp(AeriUi.MARGIN), dp(4))
            addView(searchBar, LinearLayout.LayoutParams(MATCH_PARENT, dp(54)))
        }
        page.addView(wrapper, page.indexOfChild(scroll), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        conversationsLink(body)
        val canDelete = actions.canDeleteHistory()
        if (canDelete) actionButton(body, R.string.aeri_clear_history) {
            confirm(activity.getString(R.string.aeri_clear_history_confirmation), R.string.aeri_clear) {
                // Honor the confirmed deletion even if the library closes before Chromium finishes.
                clearConversations(body, token)
                actions.clearHistory(Runnable { if (current(token)) history?.search(field.text.toString().trim()) })
            }
        }
        val entries = column()
        body.addView(entries, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        entries.addView(message(R.string.aeri_loading))
        val session = actions.createHistory { query, visits, more ->
            if (!current(token) || query != field.text.toString().trim()) return@createHistory
            entries.removeAllViews()
            if (visits.isEmpty()) {
                entries.addView(message(if (query.isBlank()) R.string.aeri_no_history else R.string.aeri_no_history_results))
            } else {
                visits.forEach { visit ->
                    val remove = if (canDelete) AeriUi.button(activity, Icon.CLOSE, R.string.aeri_close_tab) {
                        history?.remove(visit.id)
                    }.apply { contentDescription = activity.getString(R.string.aeri_remove_visit, visit.title) }
                    else null
                    addRow(entries, Icon.HISTORY, visit.title,
                        "${host(visit.url)} · ${dateTime.format(Date(visit.time))}", remove,
                        grouped = false) { openSite(visit.url) }
                }
            }
            if (more) actionButton(entries, R.string.aeri_more_history) { history?.more() }
        }
        history = session
        val search = Runnable { if (current(token)) session.search(field.text.toString().trim()) }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                field.removeCallbacks(search)
                field.postDelayed(search, 150)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        session.search("")
    }

    private fun conversationsLink(body: LinearLayout) {
        if (showConversationHistory) {
            preference(group(body), R.string.aeri_conversations, Icon.CONVERSATIONS) { open(Screen.CONVERSATIONS) }
        }
    }

    private fun changeConversations(body: LinearLayout, token: Int, change: suspend () -> Unit) {
        work.launch {
            try {
                withContext(NonCancellable) { change() }
            } catch (_: IOException) {
                if (current(token)) body.addView(message(R.string.aeri_conversations_change_error))
            }
        }
    }

    private fun clearConversations(body: LinearLayout, token: Int) =
        changeConversations(body, token) { AeriAiHistory.clear(activity) }

    private fun conversations(body: LinearLayout, scroll: ScrollView, token: Int, menu: View) {
        fun read(item: AeriAiHistory.Item) {
            selectedConversation = item.id
            conversationListOffset = scroll.scrollY
            open(Screen.TRANSCRIPT)
        }
        val list = AeriConversationList(activity, conversationQuery, { query ->
            conversationQuery = query
            scroll.scrollTo(0, 0)
        }, ::read) { item -> showConversationMenu(body, token, item) { read(item) } }
        page.addView(list.searchBar, page.indexOfChild(scroll),
            LinearLayout.LayoutParams(MATCH_PARENT, dp(48)).apply {
                marginStart = dp(AeriUi.MARGIN)
                marginEnd = dp(AeriUi.MARGIN)
                bottomMargin = dp(6)
            })
        val status = message(R.string.aeri_loading)
        body.addView(status)
        body.addView(list.view)
        var firstLoad = true
        conversationJob = work.launch {
            AeriAiHistory.revision.collectLatest {
                val items = try {
                    AeriAiHistory.recent(activity)
                } catch (_: IOException) {
                    if (current(token)) {
                        list.view.visibility = View.GONE
                        list.searchBar.visibility = View.GONE
                        menu.visibility = View.GONE
                        status.setText(R.string.aeri_conversations_load_error)
                        status.visibility = View.VISIBLE
                    }
                    return@collectLatest
                }
                if (!current(token)) return@collectLatest
                status.visibility = View.GONE
                list.view.visibility = View.VISIBLE
                menu.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
                list.submit(items)
                if (firstLoad && conversationListOffset > 0) scroll.post { scroll.scrollTo(0, conversationListOffset) }
                firstLoad = false
            }
        }
    }

    private fun showConversationMenu(
        body: LinearLayout, token: Int, item: AeriAiHistory.Item? = null, read: (() -> Unit)? = null,
    ) {
        if (libraryMenu != null || !current(token)) return
        hideSettingsKeyboard()
        val sheet = AeriModalSheet(activity, R.string.aeri_conversations_options) { libraryMenu = null }
        sheet.body.setPadding(dp(AeriUi.MARGIN), dp(16), dp(AeriUi.MARGIN), dp(6))
        if (item != null) {
            sheet.body.addView(sectionTitle(item.title).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        val list = group(sheet.body)
        if (item != null && read != null) {
            addRow(list, Icon.CONVERSATIONS, activity.getString(R.string.aeri_conversations_read), null, null, grouped = false) {
                sheet.dismiss()
                read()
            }
            addDivider(list)
        }
        val action = if (item == null) R.string.aeri_clear_conversations else R.string.aeri_delete_conversation
        addRow(list, Icon.DELETE, activity.getString(action), null, null, grouped = false) {
            sheet.dismiss()
            if (item == null) {
                confirm(activity.getString(R.string.aeri_clear_conversations_prompt), R.string.aeri_clear) {
                    clearConversations(body, token)
                }
            } else {
                confirm(activity.getString(R.string.aeri_delete_conversation_prompt, item.title), R.string.aeri_delete_conversation) {
                    changeConversations(body, token) { AeriAiHistory.delete(activity, item.id) }
                }
            }
        }
        libraryMenu = sheet
        if (!sheet.show()) libraryMenu = null
    }

    private fun conversation(body: LinearLayout, token: Int) {
        if (!showConversationHistory) return
        body.addView(message(R.string.aeri_loading))
        conversationJob = work.launch {
            val talk = try {
                AeriAiHistory.read(activity, selectedConversation)
            } catch (_: IOException) {
                body.removeAllViews()
                body.addView(message(R.string.aeri_conversations_load_error))
                return@launch
            }
            if (!current(token)) return@launch
            body.removeAllViews()
            if (talk == null) {
                back()
                return@launch
            }
            val item = talk.item
            body.addView(AeriUi.text(activity, 24f).apply {
                text = item.title
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                ViewCompat.setAccessibilityHeading(this, true)
            })
            val provider = if (item.external) R.string.aeri_ai_chatgpt else R.string.aeri_ai_on_device
            body.addView(message("${activity.getString(provider)} · ${dateTime.format(Date(item.updatedAt))}"))
            conversationAction(item)?.let { label ->
                val actions = group(body)
                preference(actions, label, if (label == R.string.aeri_chat_return_to_tab) Icon.TABS else Icon.CONVERSATIONS,
                    summary = if (label == R.string.aeri_chat_resume) activity.getString(R.string.aeri_chat_saved_basis) else null) {
                    if (openConversation(talk)) dismiss() else render()
                }
            }
            fun addAnswer(raw: String) {
                body.addView(AeriUi.text(activity, 17f).apply {
                    text = AeriAnswerFormat.render(activity, raw, talk.sources, ::openSite)
                    setTextIsSelectable(true)
                    movementMethod = LinkMovementMethod.getInstance()
                    setLineSpacing(dp(2).toFloat(), 1.07f)
                })
            }
            addAnswer(talk.answer)
            for ((question, reply) in talk.turns) {
                body.addView(AeriUi.text(activity, 16f).apply {
                    text = question
                    background = AeriUi.surface(activity, AeriUi.GROUP, 18)
                    setPaddingRelative(dp(14), dp(10), dp(14), dp(10))
                    setTextIsSelectable(true)
                    ViewCompat.setAccessibilityHeading(this, true)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    gravity = Gravity.END
                    marginStart = dp(24)
                    topMargin = dp(22)
                    bottomMargin = dp(12)
                })
                addAnswer(reply)
            }
            if (talk.sources.isNotEmpty()) {
                body.addView(sectionTitle(R.string.aeri_ai_sources), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(24)
                })
                val list = group(body)
                for (source in talk.sources) {
                    val url = source.url.toUri()
                    if (url.scheme !in setOf("https", "http") || url.host.isNullOrBlank()) continue
                    addRow(list, Icon.GLOBE, source.title.ifBlank { url.host.orEmpty() }, url.host, null) { openSite(source.url) }
                }
            }
        }
    }

    private fun stopRecentlyClosed() {
        recentlyClosed?.close()
        recentlyClosed = null
    }

    private fun recentlyClosedPage(body: LinearLayout, token: Int) {
        val entries = column()
        body.addView(entries)
        val refresh = Runnable {
            val session = recentlyClosed ?: return@Runnable
            if (!current(token)) return@Runnable
            entries.removeAllViews()
            val tabs = session.tabs()
            if (tabs.isEmpty()) entries.addView(message(R.string.aeri_no_recently_closed))
            else tabs.forEach { tab ->
                addRow(entries, Icon.TABS, tab.title.ifBlank { host(tab.url) }, host(tab.url),
                    actionView = null, grouped = false) {
                    if (session.restore(tab)) {
                        dismiss()
                        onTabRestored()
                    } else {
                        refreshRecentlyClosed(entries, token)
                    }
                }
            }
        }
        recentlyClosed = actions.createRecentlyClosed {
            entries.removeCallbacks(refresh)
            entries.post(refresh)
        }
        refresh.run()
    }

    private fun refreshRecentlyClosed(entries: LinearLayout, token: Int) {
        if (!current(token)) return
        entries.removeAllViews()
        entries.addView(message(R.string.aeri_recently_closed_unavailable))
        actionButton(entries, R.string.aeri_reload) { render() }
    }

    private fun readLater(body: LinearLayout, scroll: ScrollView) {
        val queue = AeriReadingList(activity)
        var showRead = false
        val filterLabels = listOf(R.string.aeri_read_later_unread, R.string.aeri_read_later_read)
        val filters = LinearLayout(activity).apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = AeriUi.surface(activity, AeriUi.GROUP, 20)
        }
        val inset = dp(AeriUi.MARGIN)
        page.addView(filters, page.indexOfChild(scroll), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = inset
            marginEnd = inset
            bottomMargin = dp(16)
        })

        fun showArticles() {
            body.removeAllViews()
            val all = queue.entries()
            val readCount = all.count { it.read }
            val counts = listOf(all.size - readCount, readCount)
            filterLabels.forEachIndexed { index, label ->
                (filters.getChildAt(index) as TextView).text = activity.getString(
                    R.string.aeri_read_later_filter_count, activity.getString(label), counts[index],
                )
            }
            val visible = all.filter { it.read == showRead }
            if (visible.isEmpty()) {
                val blank = if (showRead) R.string.aeri_read_later_read_empty
                    else if (all.isEmpty()) R.string.aeri_read_later_empty
                    else R.string.aeri_read_later_unread_empty
                body.addView(column().apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(24), dp(32), dp(24), dp(26))
                    addView(glyph(Icon.READER).apply {
                        setColorFilter(AeriUi.onPill(activity))
                        background = AeriUi.surface(activity, AeriUi.PILL, 18)
                    }, LinearLayout.LayoutParams(dp(52), dp(52)))
                    addView(message(blank).apply { gravity = Gravity.CENTER },
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                return
            }
            for (entry in visible) {
                body.addView(readLaterArticle(entry) { action ->
                    if (action == R.string.aeri_remove_read_later) queue.remove(entry.url)
                    else queue.mark(entry.url, !entry.read)
                    showArticles()
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
            }
        }

        for (read in listOf(false, true)) {
            val tab = AeriUi.text(activity, 14f).apply {
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                isFocusable = true
                minHeight = dp(AeriUi.TARGET)
                setPaddingRelative(dp(8), dp(6), dp(8), dp(6))
                setOnClickWithHaptic {
                    if (showRead != read) {
                        showRead = read
                        styleReadingFilters(filters, showRead)
                        scroll.scrollTo(0, 0)
                        showArticles()
                    }
                }
            }
            filters.addView(tab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        styleReadingFilters(filters, showRead)
        showArticles()
    }

    private fun styleReadingFilters(filters: LinearLayout, showRead: Boolean) {
        for (index in 0 until filters.childCount) {
            val tab = filters.getChildAt(index) as TextView
            val selected = (index == 1) == showRead
            tab.isSelected = selected
            tab.background = AeriUi.ripple(activity, if (selected) AeriUi.PILL else Color.TRANSPARENT, 16)
            tab.setTextColor(if (selected) AeriUi.onPill(activity) else color(AeriUi.MUTED))
        }
    }

    private fun readLaterArticle(entry: AeriReadingList.Entry, onAction: (Int) -> Unit): LinearLayout {
        val source = host(entry.url)
        return column().apply {
            setPaddingRelative(dp(16), dp(2), dp(8), dp(16))
            background = AeriUi.ripple(activity, AeriUi.GROUP, 22)
            isFocusable = true
            setOnClickWithHaptic { openSite(entry.url) }

            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                val sourceColor = if (entry.read) color(AeriUi.MUTED) else AeriUi.accent(activity)
                addView(glyph(Icon.GLOBE, 16).apply { setColorFilter(sourceColor) },
                    LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
                addView(AeriUi.text(activity, 13f).apply {
                    text = source
                    setTextColor(sourceColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(AeriUi.button(activity, Icon.MORE, R.string.aeri_read_later) {
                    showReadLaterMenu(entry, onAction)
                }.apply {
                    contentDescription = activity.getString(R.string.aeri_read_later_item_options, entry.title)
                }, LinearLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET)))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(AeriUi.text(activity, 19f).apply {
                text = entry.title.ifBlank { source }
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
        }
    }

    private fun showReadLaterMenu(entry: AeriReadingList.Entry, onAction: (Int) -> Unit) {
        if (libraryMenu != null) return
        val sheet = AeriModalSheet(activity, R.string.aeri_read_later) { libraryMenu = null }
        sheet.body.setPadding(dp(AeriUi.MARGIN), dp(16), dp(AeriUi.MARGIN), dp(6))
        sheet.body.addView(AeriUi.text(activity, 17f).apply {
            text = entry.title
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            ViewCompat.setAccessibilityHeading(this, true)
            setPadding(dp(10), dp(4), dp(10), dp(14))
        })
        val list = group(sheet.body)
        val mark = if (entry.read) R.string.aeri_mark_unread else R.string.aeri_mark_read
        addRow(list, if (entry.read) Icon.RELOAD else Icon.READER, activity.getString(mark),
            null, null, grouped = false) {
            sheet.dismiss()
            onAction(mark)
        }
        addDivider(list)
        val remove = R.string.aeri_remove_read_later
        addRow(list, Icon.DELETE, activity.getString(remove), null, null, grouped = false) {
            sheet.dismiss()
            onAction(remove)
        }
        libraryMenu = sheet
        if (!sheet.show()) libraryMenu = null
    }

    private fun pins(body: LinearLayout, token: Int) {
        body.addView(message(R.string.aeri_loading))
        searchActions.loadPins(Callback { saved ->
            if (!current(token)) return@Callback
            val pins = preferences.orderedPins(saved)
            body.removeAllViews()
            val files = group(body)
            preference(files, R.string.aeri_import_pins, Icon.DOWNLOAD) { transferPins(false, pins, token) }
            if (pins.isNotEmpty()) {
                preference(files, R.string.aeri_export_pins, Icon.SHARE) { transferPins(true, pins, token) }
            }
            pinsMessage?.let { body.addView(message(it).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }) }
            if (pins.isEmpty()) {
                body.addView(message(R.string.aeri_no_pins))
                return@Callback
            }
            val group = group(body)
            pins.forEach { pin ->
                val edit = AeriUi.button(activity, Icon.MORE, R.string.aeri_edit_pin) {
                    editingPin = pin
                    open(Screen.PIN_EDIT)
                }.apply { contentDescription = activity.getString(R.string.aeri_edit_pinned_page, pin.label) }
                website(group, Icon.PIN, pin.label, host(pin.value), edit) { openSite(pin.value) }
            }
        })
    }

    private fun editPin(body: LinearLayout, token: Int) {
        val pin = editingPin ?: return
        body.addView(sectionTitle(R.string.aeri_pin_name))
        val name = AeriUi.librarySearchField(activity, R.string.aeri_pin_name).apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(pin.label)
            background = AeriUi.surface(activity, AeriUi.GROUP, 16)
            setPaddingRelative(dp(16), 0, dp(16), 0)
        }
        body.addView(name, LinearLayout.LayoutParams(MATCH_PARENT, dp(52)))
        val status = message("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        fun save() {
            val title = name.text.toString().trim()
            when {
                title.isEmpty() -> status.setText(R.string.aeri_pin_name_required)
                actions.renamePin(pin.value, title) -> back()
                else -> status.setText(R.string.aeri_pin_edit_failed)
            }
        }
        name.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            save()
            true
        }
        actionButton(body, R.string.aeri_save_pin_name, ::save)
        body.addView(status)
        val options = group(body)
        searchActions.loadPins(Callback { saved ->
            if (!current(token)) return@Callback
            val order = preferences.orderedPins(saved).map { it.value }.toMutableList()
            val index = order.indexOf(pin.value)
            fun move(to: Int) {
                order.add(to, order.removeAt(index))
                preferences.pinOrder = order
                back()
            }
            if (index > 0) preference(options, R.string.aeri_pin_move_up, Icon.UP) { move(index - 1) }
            if (index in 0 until order.lastIndex) {
                preference(options, R.string.aeri_pin_move_down, Icon.DOWN) { move(index + 1) }
            }
            preference(options, R.string.aeri_unpin, Icon.PIN_OUTLINE) {
                if (actions.removePin(pin.value)) {
                    preferences.pinOrder = preferences.pinOrder.filterNot { it == pin.value }
                    back()
                } else {
                    status.setText(R.string.aeri_pin_edit_failed)
                }
            }
        })
    }

    private fun transferPins(export: Boolean, pins: List<AeriToolbar.Suggestion>, token: Int) {
        if (choosingFile) return
        choosingFile = true
        fun complete(label: Int, vararg values: Any) {
            choosingFile = false
            if (!current(token)) return
            pinsMessage = activity.getString(label, *values)
            render()
        }
        if (!actions.chooseFile(export, false, AeriSettingsActions.PinsFileResult { uri ->
                if (uri == null || !current(token)) {
                    choosingFile = false
                    return@PinsFileResult
                }
                work.launch {
                    val imported = try {
                        withContext(Dispatchers.IO) {
                            val resolver = activity.contentResolver
                            if (export) {
                                AeriPinsFile.write(resolver, uri, pins)
                                null
                            } else {
                                AeriPinsFile.read(resolver, uri)
                            }
                        }
                    } catch (_: IOException) {
                        complete(if (export) R.string.aeri_export_pins_failed else R.string.aeri_import_pins_failed)
                        return@launch
                    } catch (_: SecurityException) {
                        complete(if (export) R.string.aeri_export_pins_failed else R.string.aeri_import_pins_failed)
                        return@launch
                    }
                    if (!current(token)) {
                        choosingFile = false
                        return@launch
                    }
                    if (imported == null) {
                        complete(R.string.aeri_pins_exported)
                    } else if (imported.isEmpty()) {
                        complete(R.string.aeri_pin_file_empty)
                    } else {
                        val added = actions.importPins(imported)
                        if (added == null) {
                            complete(R.string.aeri_import_pins_failed)
                        } else {
                            preferences.pinOrder = pins.map { it.value } + added
                            complete(R.string.aeri_pins_imported, added.size, imported.size - added.size)
                        }
                    }
                }
            })) complete(R.string.aeri_pins_picker_unavailable)
    }

    @Suppress("DEPRECATION") // Use the package version on Android 10 and 11 as well.
    private fun about(body: LinearLayout, token: Int) {
        val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
        body.addView(AeriUi.text(activity, 24f).apply {
            text = activity.applicationInfo.loadLabel(activity.packageManager)
            setPadding(dp(6), dp(4), dp(6), dp(8))
        })
        val fields = group(body)
        val engineVersion = VersionInfo.getProductVersion()
        if (version != engineVersion) {
            preference(fields, R.string.aeri_browser_version, icon = Icon.TABS, summary = version)
        }
        preference(fields, R.string.aeri_chromium_version, icon = Icon.GLOBE, summary = engineVersion)
        if (activity.packageName == "org.aeribrowser") {
            AeriUpdates.installedVersion(activity)?.let { updateCheck(body, token, it) }
            preference(fields, R.string.aeri_open_source_licenses, icon = Icon.LIST) {
                openSite("chrome://credits/")
            }
        }
        val copy = AeriUi.button(activity, Icon.COPY, R.string.aeri_copy_build_id) {
            buildId?.let { id ->
                activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                    ClipData.newPlainText(activity.getString(R.string.aeri_build_id), id),
                )
            }
        }
        val build = preference(fields, R.string.aeri_build_id, icon = Icon.LIST,
            summary = activity.getString(R.string.aeri_loading), actionView = copy)
        fun show(id: String?) {
            build.text = id?.take(16) ?: activity.getString(R.string.aeri_build_id_unavailable)
            copy.isEnabled = id != null
            copy.alpha = if (id == null) 0.4f else 1f
        }
        if (buildId != null) {
            show(buildId)
            return
        }
        copy.isEnabled = false
        copy.alpha = 0.4f
        aboutJob = work.launch {
            val id = withContext(Dispatchers.IO) {
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    File(activity.applicationInfo.sourceDir).inputStream().use { input ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            digest.update(buffer, 0, read)
                        }
                    }
                    digest.digest().joinToString("") { "%02x".format(it) }
                } catch (_: IOException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
            }
            if (current(token)) {
                buildId = id
                show(id)
            }
        }
    }

    private fun updateCheck(body: LinearLayout, token: Int, installed: String) {
        val rows = group(body)
        val offer = column()
        lateinit var status: TextView
        status = preference(rows, R.string.aeri_update_check, Icon.RELOAD, summary = "GitHub Releases") {
            if (updateJob?.isActive == true) return@preference
            offer.removeAllViews()
            status.setText(R.string.aeri_update_checking)
            updateJob = work.launch {
                val release = try {
                    AeriUpdates.latest()
                } catch (_: AeriUpdates.RateLimited) {
                    status.setText(R.string.aeri_update_rate_limited)
                    return@launch
                } catch (_: IOException) {
                    status.setText(R.string.aeri_update_unreachable)
                    return@launch
                } catch (_: JSONException) {
                    status.setText(R.string.aeri_update_invalid)
                    return@launch
                }
                if (!current(token)) return@launch
                if (release == null) {
                    status.setText(R.string.aeri_update_no_release)
                } else if (!AeriUpdates.isNewer(release.version, installed)) {
                    status.setText(R.string.aeri_update_current)
                } else {
                    status.text = activity.getString(R.string.aeri_update_available, release.version)
                    preference(offer, R.string.aeri_update_action, Icon.DOWNLOAD,
                        summary = android.text.format.Formatter.formatShortFileSize(activity, release.size)) {
                        showUpdate(release, null)
                    }
                }
            }
        }
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        rows.addView(offer)
        val resumeOffer = column()
        rows.addView(resumeOffer)
        work.launch {
            val pending = try {
                AeriUpdateDownload(activity.applicationContext).pending()
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            }
            if (current(token) && pending != null) {
                preference(resumeOffer, R.string.aeri_update_continue, Icon.DOWNLOAD,
                    summary = activity.getString(R.string.aeri_update_available, pending.version)) {
                    showUpdate(null, pending)
                }
            }
        }
    }

    private fun confirm(prompt: String, label: Int, accept: () -> Unit) {
        val confirmation = AeriUi.dialog(activity, android.R.style.Theme_Material_Dialog_Alert)
        confirmation.requestWindowFeature(Window.FEATURE_NO_TITLE)
        confirmation.window?.setBackgroundDrawable(AeriUi.surface(activity, Color.TRANSPARENT, 0))
        val panel = column().apply {
            background = AeriUi.surface(activity, AeriUi.SURFACE, 28)
            setPadding(dp(AeriUi.MARGIN), dp(AeriUi.MARGIN), dp(AeriUi.MARGIN), dp(AeriUi.GAP))
            addView(AeriUi.text(activity, 16f).apply { text = prompt })
            addView(LinearLayout(activity).apply {
                gravity = Gravity.END
                actionButton(this, R.string.aeri_cancel) { confirmation.dismiss() }
                actionButton(this, label) {
                    confirmation.dismiss()
                    accept()
                }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        confirmation.setContentView(panel)
        confirmation.show()
        confirmation.window?.setLayout(
            minOf(dp(420), dialog.window?.decorView?.width?.minus(dp(2 * AeriUi.MARGIN)) ?: dp(320)),
            WRAP_CONTENT,
        )
    }

    private fun openSite(url: String) {
        dismiss()
        openPage(url)
    }

    private fun preference(
        group: LinearLayout,
        label: Int,
        icon: Icon,
        summary: String? = null,
        actionView: View? = null,
        click: (() -> Unit)? = null,
    ): TextView {
        val detail = addRow(group, icon, activity.getString(label), summary, actionView, click = click)
        group.getChildAt(group.childCount - 1).tag = label
        return detail
    }

    private fun website(
        group: LinearLayout, icon: Icon, title: String, subtitle: String, actionView: View?,
        click: () -> Unit,
    ) = addRow(group, icon, title, subtitle, actionView, click = click)

    private fun addRow(
        group: LinearLayout, icon: Icon, title: String, summary: String?, actionView: View?,
        grouped: Boolean = true,
        click: (() -> Unit)?,
    ): TextView {
        val detail = AeriUi.text(activity, 13f, AeriUi.MUTED).apply {
            text = summary
            visibility = if (summary == null) View.GONE else View.VISIBLE
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val row = row(grouped).apply {
            if (click != null) {
                background = AeriUi.ripple(activity, Color.TRANSPARENT, 16)
                isFocusable = true
                setOnClickWithHaptic { click() }
            }
            addView(glyph(icon), LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
            addView(column().apply {
                addView(AeriUi.text(activity, 16f).apply {
                    text = title
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(detail)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (actionView != null) {
                val width = if (actionView is Switch || actionView is LinearLayout) WRAP_CONTENT else dp(AeriUi.TARGET)
                addView(actionView, LinearLayout.LayoutParams(width, dp(AeriUi.TARGET)))
            } else if (click != null && grouped) {
                addView(glyph(Icon.FORWARD, 18), LinearLayout.LayoutParams(dp(32), dp(24)))
            }
        }
        if (grouped) addDivider(group)
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return detail
    }

    private fun glyph(icon: Icon, size: Int = 24) = ImageView(activity).apply {
        setImageDrawable(AeriUi.icon(activity, icon, size))
        scaleType = ImageView.ScaleType.CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun radio(group: LinearLayout, label: String, checked: Boolean, enabled: Boolean = true, click: () -> Unit) {
        val option = AeriUi.radioButton(activity).apply {
            text = label
            setTextColor(color(AeriUi.TEXT))
            textSize = 16f
            isChecked = checked
            isEnabled = enabled
            buttonTintList = stateColors(AeriUi.accent(activity), color(AeriUi.MUTED))
            setPaddingRelative(dp(2), 0, dp(16), 0)
            background = AeriUi.ripple(activity, Color.TRANSPARENT, 12)
            setOnClickWithHaptic { click() }
        }
        addDivider(group)
        option.minimumHeight = dp(54)
        group.addView(option, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun actionButton(parent: LinearLayout, label: Int, click: () -> Unit) {
        val button = AeriUi.text(activity, 14f).apply {
            setText(label)
            gravity = Gravity.CENTER
            isFocusable = true
            setPaddingRelative(dp(18), 0, dp(18), 0)
            background = AeriUi.ripple(activity, AeriUi.GROUP, 22)
            setOnClickWithHaptic { click() }
        }
        parent.addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)).apply {
            topMargin = dp(10)
            if (parent.orientation == LinearLayout.HORIZONTAL) marginStart = dp(8)
        })
    }

    private fun group(parent: LinearLayout) = column().also { group ->
        group.background = AeriUi.surface(activity, AeriUi.GROUP, 16)
        group.clipToOutline = true
        parent.addView(group, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(AeriUi.GAP) })
    }

    @SuppressLint("UseKtx") // Aeri's Chromium target does not include AndroidX Core KTX.
    private fun addDivider(group: LinearLayout) {
        if (group.childCount == 0) return
        group.addView(View(activity).apply {
            setBackgroundColor(color(AeriUi.SURFACE))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
    }

    private fun sectionTitle(label: Int) = sectionTitle(activity.getString(label))

    private fun sectionTitle(title: String) = AeriUi.text(activity, 13f, AeriUi.MUTED).apply {
        text = title
        setPadding(dp(8), dp(4), dp(8), dp(10))
        ViewCompat.setAccessibilityHeading(this, true)
    }

    private fun message(label: Int) = message(activity.getString(label))
    private fun message(text: String) = AeriUi.text(activity, 15f, AeriUi.MUTED).apply {
        setText(text)
        setPadding(dp(6), dp(12), dp(6), dp(12))
    }

    private fun row(grouped: Boolean) = LinearLayout(activity).apply {
        minimumHeight = dp(56)
        gravity = Gravity.CENTER_VERTICAL
        val horizontal = dp(if (grouped) 14 else 4)
        setPaddingRelative(horizontal, dp(4), horizontal, dp(4))
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun host(url: String) = GURL(url).host.ifBlank { url }
    private fun current(token: Int) = dialog.isShowing && token == generation
    private fun color(role: Int) = AeriUi.color(activity, role)
    private fun dp(value: Int) = AeriUi.dp(activity, value)
    private fun stateColors(checked: Int, normal: Int) =
        ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(checked, normal))
}

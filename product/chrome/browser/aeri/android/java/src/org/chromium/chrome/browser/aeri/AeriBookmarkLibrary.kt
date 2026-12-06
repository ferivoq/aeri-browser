// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.InsetDrawable
import android.text.InputFilter
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.Slide
import android.transition.TransitionSet
import android.transition.TransitionManager
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import java.io.IOException
import java.text.NumberFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.chromium.base.Callback
import org.chromium.chrome.browser.aeri.AeriBookmarks.Entry
import org.chromium.chrome.browser.aeri.AeriUi.Icon
import org.chromium.url.GURL

/** Bookmark browser and destination picker, shared by the library and Page info. */
internal class AeriBookmarkLibrary(
    private val activity: Activity,
    private val bookmarks: AeriBookmarks,
    private val files: AeriSettingsActions,
    search: AeriToolbar.SearchActions,
    private val draft: AeriBookmarks.Link?,
    initialSpace: String,
    private val overview: AeriTabOverview?,
    private val liveBounds: () -> Rect?,
    private val currentLink: () -> AeriBookmarks.Link?,
    private val onSelectSpace: (String) -> Unit,
    private val onRemoveSpace: (String) -> Unit,
    private val onMoveTab: (String) -> Boolean,
    private val onNewTab: () -> Unit,
    private val preparePage: (String?, () -> Unit) -> Boolean,
    private val finishPage: () -> Unit,
    private val updateBar: () -> Unit,
    private val onClosed: () -> Unit,
) {
    private enum class Operation { NEW_SPACE, NEW_FOLDER, RENAME, REMOVE }
    private data class Editor(val operation: Operation, val target: Entry? = null)
    private data class Row(
        val item: Entry,
        val depth: Int,
        val expanded: Boolean,
        val count: Int,
        val roundTop: Boolean,
        val roundBottom: Boolean,
    )

    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val folderCountFormat = NumberFormat.getIntegerInstance(activity.resources.configuration.locales[0])
    private val originIcons = LruCache<String, Deferred<Bitmap?>>(64)
    private val iconRequests = Semaphore(3)
    private val faviconSession = lazy {
        search.createSuggestions(BrowserController.BrowserMode.REGULAR) { _, _, _, _ -> }
    }
    private val dialog = if (overview == null) ComponentDialog(activity, android.R.style.Theme_Material_NoActionBar) else null
    private val root = column()
    private var hostWindow: Window? = null
    private var closed = false
    private var closing = false
    private var afterClose: (() -> Unit)? = null
    var openingPage = false
        private set
    // The full-size preview covers the floating bar until handoff. Start the real bar's
    // slide when this layer is removed so its motion is visible in both styles.
    val coversLivePage get() = overview == null || openingPage
    private val windowRoot = AeriSpaceDrawer(activity, root, overview == null, ::openPreview, ::canDismissDrawer,
        ::drawerMoved, ::closeNow).apply {
        ViewCompat.setAccessibilityPaneTitle(this, activity.getString(R.string.aeri_bookmarks))
    }
    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackStarted(backEvent: BackEventCompat) {
            if (canDismissDrawer()) syncOrigin()
        }
        override fun handleOnBackProgressed(backEvent: BackEventCompat) {
            if (canDismissDrawer()) windowRoot.backProgress(backEvent.progress)
        }
        override fun handleOnBackCancelled() {
            if (canDismissDrawer()) windowRoot.settle(true)
        }
        override fun handleOnBackPressed() = back()
    }
    private fun canDismissDrawer() = !closing && editor == null && moving == null && !movingTab && location.isSpace
    private var location = bookmarks.find(initialSpace) ?: bookmarks.home
    private val expanded = bookmarks.expandedFolders()
    private var moving: Entry? = null
    private var movingTab = false
    private var tabMoveOrigin = AeriBookmarks.HOME_ID
    private var editor: Editor? = null
    private var options: AeriModalSheet? = null
    private var importing = false
    private var importMessage: String? = null
    private val title = AeriUi.text(activity, 22f)
    private val header: LinearLayout
    private val menuButton = AeriUi.button(activity, Icon.MORE, R.string.aeri_bookmark_actions) { showOptions(null) }
    private val spaces = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
    }
    private val rail = HorizontalScrollView(activity).apply {
        isHorizontalScrollBarEnabled = false
        addView(spaces, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
    }
    private val folderLabel = AeriUi.text(activity, 24f).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val selectionLabel = AeriUi.text(activity, 15f, AeriUi.MUTED).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private var chipsKey: List<Pair<String, String>> = emptyList()
    private var chipSelection: String? = null
    private val chips = mutableMapOf<String, LinearLayout>()
    private var rows = BookmarkRows()
    private fun newList(adapterRows: BookmarkRows) = RecyclerView(activity).apply {
        layoutManager = LinearLayoutManager(activity)
        adapter = adapterRows
        itemAnimator = DefaultItemAnimator().apply {
            supportsChangeAnimations = false
            addDuration = 150L
            removeDuration = 130L
            moveDuration = 195L
        }
        setHasFixedSize(true)
        clipToPadding = false
        setPadding(dp(12), 0, dp(16), dp(16))
    }
    private var list = newList(rows)
    private var empty = column()
    private val pages = FrameLayout(activity)
    private fun newPage() = FrameLayout(activity).apply {
        addView(list, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
    }
    private var page = newPage()
    private val browse = column()
    private val form = column().apply { setPadding(dp(18), dp(10), dp(18), dp(16)) }
    private val scrollForm = android.widget.ScrollView(activity).apply { addView(form) }
    private val footer = column().apply { setPadding(dp(10), dp(8), dp(14), dp(12)) }
    private val status = AeriUi.text(activity, 14f, AeriUi.MUTED).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(dp(4), 0, dp(4), dp(8))
    }

    init {
        val back = AeriUi.button(activity, Icon.BACK, R.string.aeri_go_back_settings) { back() }
        header = AeriUi.libraryHeader(activity, title, back, listOf(menuButton))
        root.addView(rail, LinearLayout.LayoutParams(MATCH_PARENT, dp(AeriUi.TARGET)).apply {
            marginStart = dp(12)
            marginEnd = dp(16)
            topMargin = dp(8)
            bottomMargin = dp(12)
        })
        root.addView(header, AeriUi.libraryHeaderParams(activity))
        root.addView(browse, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(scrollForm, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        browse.addView(folderLabel, wide().apply { setMargins(dp(20), dp(14), dp(20), dp(12)) })
        browse.addView(selectionLabel, wide().apply { setMargins(dp(20), 0, dp(20), dp(12)) })
        pages.addView(page)
        browse.addView(pages, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(footer, wide())
        windowRoot.rail = rail
        ViewCompat.setOnApplyWindowInsetsListener(windowRoot) { _, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            windowRoot.setSystemInsets(safe.top, safe.bottom)
            root.setPadding(safe.left, safe.top, safe.right, maxOf(safe.bottom, ime.bottom))
            insets
        }
        dialog?.apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(windowRoot)
            setOnDismissListener { closeNow() }
            onBackPressedDispatcher.addCallback(backCallback)
        }
    }

    private fun syncOrigin() {
        windowRoot.source = if (overview == null || openingPage) liveBounds() else overview.spaceOrigin()
    }

    @Suppress("DEPRECATION")
    fun show(dragging: Boolean): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        syncOrigin()
        if (overview != null) {
            hostWindow = overview.attachSpaces(windowRoot, backCallback) ?: return false
            windowRoot.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {}
                override fun onViewDetachedFromWindow(view: View) {
                    if (!closed) activity.window.decorView.post { closeNow() }
                }
            })
        } else {
            val window = dialog?.window ?: return false
            hostWindow = window
            window.setBackgroundDrawable(AeriUi.surface(activity, Color.TRANSPARENT, 0))
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setWindowAnimations(0)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            WindowCompat.setDecorFitsSystemWindows(window, false)
            dialog.show()
            window.setLayout(MATCH_PARENT, MATCH_PARENT)
            WindowCompat.getInsetsController(window, windowRoot).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
        render()
        ViewCompat.requestApplyInsets(windowRoot)
        if (!dragging) OneShotPreDrawListener.add(windowRoot) {
            if (!closing && !closed) windowRoot.settle(true)
        }
        return true
    }

    fun dragOpen(distance: Float) {
        if (!closed && !closing && windowRoot.width > 0) windowRoot.dragOpen(distance)
    }

    fun settleDrag(open: Boolean) {
        if (closed) return
        closing = !open
        windowRoot.settle(open)
    }

    private fun drawerMoved(fraction: Float, preview: Boolean) {
        if (!openingPage) overview?.moveForSpaces(fraction, preview)
    }

    private fun openPreview() {
        if (overview?.previewTab != null) openBookmark(null) else dismiss()
    }

    private fun openBookmark(url: String?, row: View? = null) {
        if (closing || closed) return
        closing = true
        openingPage = true
        updateBar()
        val origin = row?.let { view ->
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
        }
        val accepted = preparePage(url) {
            if (!closed) {
                overview?.revealBehindBookmarks()
                syncOrigin()
                afterClose = finishPage
                windowRoot.exitToPage(origin)
            }
        }
        if (!accepted) {
            closing = false
            openingPage = false
            updateBar()
        }
    }

    fun dismiss() = dismissThen(null)

    private fun dismissThen(next: (() -> Unit)?) {
        if (closed || closing) return
        syncOrigin()
        closing = true
        afterClose = next
        windowRoot.settle(false)
    }

    fun closeNow() {
        if (closed) return
        closed = true
        windowRoot.stop()
        TransitionManager.endTransitions(spaces)
        backCallback.remove()
        overview?.detachSpaces(windowRoot)
        dialog?.dismiss()
        options?.dismiss(animate = false)
        work.cancel()
        if (faviconSession.isInitialized()) faviconSession.value?.close()
        onClosed()
        afterClose?.invoke()
    }

    fun setPreview(tabId: Int?, bitmap: Bitmap?) {
        if (openingPage || closed) return
        val current = overview?.previewTab
        windowRoot.setHasPage(overview == null || current != null, opensTab = current != null)
        val image = when {
            overview == null -> bitmap
            current == null -> null
            current.value == tabId && bitmap != null -> bitmap
            else -> overview.spaceImage()
        }
        windowRoot.setBitmap(image)
    }

    private fun navigate(entry: Entry, direction: Int = 0) {
        val outgoing = page
        if (direction != 0 && browse.isShown && pages.width > 0 && ValueAnimator.areAnimatorsEnabled()) {
            while (pages.childCount > 1) {
                val previous = pages.getChildAt(0)
                previous.animate().cancel()
                pages.removeView(previous)
            }
            outgoing.animate().cancel()
            outgoing.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            outgoing.isEnabled = false
            rows = BookmarkRows()
            list = newList(rows)
            empty = column()
            page = newPage()
            pages.addView(page)
            val travel = pages.width.toFloat() * direction *
                if (root.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
            page.translationX = travel
            val ease = PathInterpolator(.23f, .05f, .20f, 1f)
            val incoming = page
            OneShotPreDrawListener.add(incoming) {
                if (!closed && page === incoming) {
                    incoming.animate().translationX(0f).setDuration(370).setInterpolator(ease).start()
                    outgoing.animate().translationX(-travel).setDuration(370).setInterpolator(ease)
                        .withEndAction { pages.removeView(outgoing) }.start()
                }
            }
        }
        location = entry
        render()
        list.scrollToPosition(0)
    }

    private fun back() {
        if (closing || closed) return
        val currentEditor = editor
        val parent = location.parent?.let(bookmarks::find)
        when {
            currentEditor != null -> {
                hideKeyboard()
                editor = null
                render()
            }
            movingTab -> {
                movingTab = false
                navigate(bookmarks.find(tabMoveOrigin) ?: bookmarks.home, -1)
            }
            parent != null -> navigate(parent, -1)
            moving != null -> {
                val origin = moving?.parent?.let(bookmarks::find)
                moving = null
                navigate(origin ?: bookmarks.home, -1)
            }
            else -> dismiss()
        }
    }

    private fun render() {
        location = bookmarks.find(location.id) ?: bookmarks.home
        val current = editor
        val move = moving
        if (root.isLaidOut && (current == null) != browse.isShown &&
            ValueAnimator.areAnimatorsEnabled()
        ) {
            val transition = TransitionSet().apply {
                addTransition(Slide(Gravity.START).addTarget(browse))
                addTransition(Slide(Gravity.END).addTarget(scrollForm))
                duration = 310
            }
            TransitionManager.beginDelayedTransition(root, transition)
        }
        browse.visibility = if (current == null) View.VISIBLE else View.GONE
        scrollForm.visibility = if (current == null) View.GONE else View.VISIBLE
        val picking = move != null || draft != null || movingTab
        rail.visibility = if (current == null) View.VISIBLE else View.GONE
        header.visibility = if (picking || current != null) View.VISIBLE else View.GONE
        menuButton.visibility = if (current == null && move == null && !movingTab) View.VISIBLE else View.GONE
        footer.removeAllViews()
        if (current != null) {
            renderEditor(current)
            return
        }
        title.setText(when {
            movingTab -> R.string.aeri_move_current_tab
            move != null -> R.string.aeri_choose_bookmark_destination
            draft != null -> R.string.aeri_add_bookmark
            else -> R.string.aeri_bookmarks
        })
        val space = generateSequence(location) { entry -> entry.parent?.let(bookmarks::find) }.last()
        renderRail(space, picking)
        folderLabel.visibility = if (location.isSpace) View.GONE else View.VISIBLE
        folderLabel.text = label(location)
        selectionLabel.visibility = if (move != null || draft != null) View.VISIBLE else View.GONE
        selectionLabel.text = move?.title ?: draft?.title
        val entries = visibleRows(picking)
        rows.submitList(entries)
        val showEmpty = entries.isEmpty() && !movingTab
        empty.visibility = if (showEmpty) View.VISIBLE else View.GONE
        if (showEmpty) renderEmpty(picking)
        importMessage?.let { footer.addView(status.apply { text = it }, wide()) }
        footer.visibility = View.VISIBLE
        val controls = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.END }
        footer.addView(controls, wide())
        if (picking) {
            if (!movingTab) controls.addView(action(
                activity.getString(R.string.aeri_new_bookmark_folder), Icon.FOLDER, false,
            ) { edit(Editor(Operation.NEW_FOLDER)) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            val save = action(activity.getString(
                if (move != null || movingTab) R.string.aeri_move_bookmark_here else R.string.aeri_save_bookmark_here,
            ), null, true) {
                val accepted = when {
                    movingTab -> onMoveTab(location.id)
                    move != null -> bookmarks.move(move.id, location.id)
                    else -> draft?.let { bookmarks.save(location.id, it) } == true
                }
                if (!accepted) {
                    importMessage = activity.getString(R.string.aeri_bookmarks_save_failed)
                    render()
                } else if (move != null || movingTab) {
                    if (move != null) onSelectSpace(space.id)
                    moving = null
                    movingTab = false
                    navigate(space, -1)
                } else dismiss()
            }
            if (move != null) AeriUi.enable(save, bookmarks.canMove(move.id, location.id))
            if (movingTab) AeriUi.enable(save, location.id != tabMoveOrigin)
            controls.addView(save, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        } else {
            controls.addView(AeriUi.button(activity, Icon.MORE, R.string.aeri_bookmark_actions) {
                showOptions(null)
            }, LinearLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET)))
            controls.addView(android.widget.Space(activity), LinearLayout.LayoutParams(0, 1, 1f))
            val add = AeriUi.button(activity, Icon.PLUS, R.string.aeri_spaces_add, AeriUi.PILL) {
                showOptions(null, adding = true)
            }
            controls.addView(add, LinearLayout.LayoutParams(dp(50), dp(50)))
        }
    }

    private fun chipBackground(selected: Boolean) = InsetDrawable(
        AeriUi.ripple(activity, if (selected) AeriUi.PILL else AeriUi.GROUP, 24),
        dp(3), dp(5), dp(3), dp(5),
    )

    private fun renderRail(space: Entry, picking: Boolean) {
        val all = bookmarks.spaces()
        val key = all.map { it.id to it.title }
        val animate = key == chipsKey && chipSelection != space.id && rail.isLaidOut &&
            ValueAnimator.areAnimatorsEnabled()
        if (key != chipsKey) {
            TransitionManager.endTransitions(spaces)
            chipsKey = key
            chips.clear()
            spaces.removeAllViews()
            for (entry in all) {
                val chip = LinearLayout(activity).apply {
                    gravity = Gravity.CENTER
                    minimumWidth = dp(AeriUi.TARGET)
                    isFocusable = true
                    setPaddingRelative(dp(10), 0, dp(10), 0)
                    addView(ImageView(activity).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(dp(18), dp(18)))
                    addView(AeriUi.text(activity, 15f).apply {
                        maxWidth = dp(144)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(6) })
                }
                chips[entry.id] = chip
                spaces.addView(chip, LinearLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET)))
            }
        }
        chipSelection = space.id
        val currentIndex = all.indexOfFirst { it.id == space.id }
        val selected = chips[space.id] ?: return
        // Read the final layout before ChangeBounds temporarily restores the starting bounds.
        OneShotPreDrawListener.add(rail) {
            if (chipSelection == space.id) {
                val peek = dp(8)
                if (selected.left < rail.scrollX) rail.smoothScrollTo(selected.left - peek, 0)
                else if (selected.right > rail.scrollX + rail.width) {
                    rail.smoothScrollTo(selected.right - rail.width + peek, 0)
                }
            }
        }
        if (animate) {
            TransitionManager.beginDelayedTransition(spaces, TransitionSet().apply {
                addTransition(ChangeBounds())
                // A disappearing Fade keeps the old title in layout while the rail is resizing.
                addTransition(Fade(Fade.IN).addTarget(TextView::class.java))
                duration = 370
                interpolator = PathInterpolator(.23f, .05f, .20f, 1f)
            })
        }
        for ((i, entry) in all.withIndex()) {
            val chip = chips.getValue(entry.id)
            val chosen = entry.id == space.id
            val mark = SpaceStyle.of(entry)
            val chipLabel = chip.getChildAt(1) as TextView
            chipLabel.setTextColor(AeriUi.onPill(activity))
            val title = label(entry)
            if (chipLabel.text != title) chipLabel.text = title
            chipLabel.visibility = if (chosen) View.VISIBLE else View.GONE
            val width = if (chosen) WRAP_CONTENT else dp(AeriUi.TARGET)
            if (chip.layoutParams.width != width) {
                chip.layoutParams = chip.layoutParams.apply { this.width = width }
            }
            if (chip.tag != mark) {
                (chip.getChildAt(0) as ImageView).apply {
                    setImageDrawable(AeriUi.icon(activity, mark.icon, 18))
                    imageTintList = ColorStateList.valueOf(mark.ink)
                }
                chip.tag = mark
            }
            if (chip.background == null || chip.isSelected != chosen) chip.background = chipBackground(chosen)
            chip.contentDescription = title
            chip.isSelected = chosen
            chip.setOnClickWithHaptic {
                if (!closing && entry.id != location.id) {
                    val direction = if (i < currentIndex) -1 else 1
                    if (!picking && i != currentIndex) windowRoot.switchPreview(direction)
                    navigate(entry, direction)
                    if (!picking) onSelectSpace(entry.id)
                }
            }
            chip.setOnLongClickListener(if (!picking) View.OnLongClickListener {
                chooseStyle(entry)
                true
            } else null)
            chip.isLongClickable = !picking
        }
    }

    private fun renderEmpty(picking: Boolean) {
        empty.removeAllViews()
        empty.setPaddingRelative(dp(12), dp(8), dp(16), 0)
        if (picking) {
            empty.addView(AeriUi.text(activity, 15f, AeriUi.MUTED).apply {
                setText(R.string.aeri_no_bookmark_folders)
            })
            return
        }
        empty.addView(AeriUi.text(activity, 19f).apply {
            setText(R.string.aeri_space_empty)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, wide().apply { marginStart = dp(12); bottomMargin = dp(12) })
        val actions = column().apply {
            background = AeriUi.surface(activity, AeriUi.GROUP, AeriUi.PAGE_INFO_RADIUS)
            clipToOutline = true
        }
        empty.addView(actions, wide())
        fun option(icon: Icon, textId: Int, run: () -> Unit) {
            actions.addView(AeriUi.text(activity, 15f).apply {
                setPaddingRelative(dp(14), 0, dp(12), 0)
                setText(textId)
                val drawable = AeriUi.icon(activity, icon, 18).apply {
                    setTint(AeriUi.accent(activity))
                    setBounds(0, 0, dp(20), dp(20))
                }
                setCompoundDrawablesRelative(drawable, null, null, null)
                compoundDrawablePadding = dp(12)
                minHeight = dp(AeriUi.TARGET)
                isFocusable = true
                background = AeriUi.ripple(activity, Color.TRANSPARENT, 12)
                setOnClickWithHaptic { run() }
            }, wide())
        }
        if (currentLink() != null) option(Icon.BOOKMARK, R.string.aeri_space_save_page) {
            currentLink()?.let {
                if (!bookmarks.save(location.id, it)) importMessage = activity.getString(R.string.aeri_bookmarks_save_failed)
            }
            render()
        }
        option(Icon.DOWNLOAD, R.string.aeri_space_import) { importBookmarks(location.id) }
    }

    private fun stylePicker(initial: SpaceStyle, change: (SpaceStyle) -> Unit): View {
        val grid = column()
        val buttons = mutableMapOf<SpaceStyle, View>()
        fun select(choice: SpaceStyle) {
            for ((style, button) in buttons) {
                button.isSelected = choice == style
                button.background = chipBackground(button.isSelected)
            }
        }
        for (styles in SpaceStyle.entries.chunked(4)) {
            val row = LinearLayout(activity)
            grid.addView(row, wide())
            for (style in styles) {
                val button = AeriUi.button(activity, style.icon, style.label) {
                    select(style)
                    change(style)
                }.apply {
                    setImageDrawable(AeriUi.icon(activity, style.icon, 20))
                    imageTintList = ColorStateList.valueOf(style.ink)
                }
                buttons[style] = button
                row.addView(button, LinearLayout.LayoutParams(0, dp(AeriUi.TARGET), 1f))
            }
        }
        select(initial)
        return grid
    }

    private fun chooseStyle(space: Entry) {
        if (closed || closing || options != null) return
        val sheet = AeriModalSheet(activity, R.string.aeri_space_icon) { options = null }
        sheet.body.setPadding(dp(18), dp(18), dp(18), dp(14))
        sheet.body.addView(AeriUi.text(activity, 19f).apply { text = label(space) }, wide())
        sheet.body.addView(stylePicker(SpaceStyle.of(space)) {
            bookmarks.setSpaceStyle(space.id, it.name)
            sheet.dismiss()
            render()
        }, wide().apply { topMargin = dp(12) })
        if (sheet.show()) options = sheet
    }

    private fun visibleRows(picking: Boolean): List<Row> {
        if (movingTab) return emptyList()
        val byParent = bookmarks.groupedEntries()
        val result = mutableListOf<Row>()
        fun append(parent: String, depth: Int) {
            for (item in byParent[parent].orEmpty().filter { it.id != moving?.id && (!picking || it.url == null) }
                .sortedBy { it.url != null }) {
                val count = byParent[item.id]?.size ?: 0
                val open = !picking && item.id in expanded && count > 0
                val startsGroup = open && depth == 0
                result.add(Row(item, depth, open, count, startsGroup, false))
                if (open) append(item.id, depth + 1)
                if (startsGroup) result[result.lastIndex] = result.last().copy(roundBottom = true)
            }
        }
        append(location.id, 0)
        return result
    }

    private fun edit(next: Editor) {
        editor = next
        render()
    }

    private fun renderEditor(current: Editor) {
        form.removeAllViews()
        footer.visibility = View.GONE
        val label = when (current.operation) {
            Operation.NEW_SPACE -> R.string.aeri_new_bookmark_space
            Operation.NEW_FOLDER -> R.string.aeri_new_bookmark_folder
            Operation.RENAME -> R.string.aeri_rename_bookmark
            Operation.REMOVE -> R.string.aeri_remove_bookmark
        }
        title.setText(label)
        val error = AeriUi.text(activity, 14f, AeriUi.MUTED).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        if (current.operation == Operation.REMOVE) {
            val target = current.target ?: return
            form.addView(AeriUi.text(activity, 16f).apply {
                text = activity.getString(
                    if (target.isSpace) R.string.aeri_remove_bookmark_space_confirm
                    else if (target.url == null) R.string.aeri_remove_bookmark_container_confirm
                    else R.string.aeri_remove_bookmark_confirm, label(target),
                )
            }, wide())
            form.addView(action(activity.getString(R.string.aeri_remove_bookmark), Icon.DELETE, true) {
                bookmarks.remove(target.id)
                if (target.isSpace) onRemoveSpace(target.id)
                editor = null
                if (location.id == target.id) navigate(target.parent?.let(bookmarks::find) ?: bookmarks.home)
                else render()
            }, wide().apply { topMargin = dp(16) })
            return
        }
        val hint = when (current.operation) {
            Operation.NEW_SPACE -> R.string.aeri_bookmark_space_name
            Operation.NEW_FOLDER -> R.string.aeri_bookmark_folder_name
            else -> R.string.aeri_bookmark_name
        }
        val field = AeriUi.librarySearchField(activity, hint).apply {
            setPaddingRelative(dp(16), 0, dp(16), 0)
            background = AeriUi.surface(activity, AeriUi.GROUP, 16)
            filters = arrayOf(InputFilter.LengthFilter(AeriBookmarks.MAX_TITLE))
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            if (current.operation == Operation.RENAME) setText(current.target?.title)
        }
        var chosenStyle = SpaceStyle.entries[bookmarks.spaces().size % SpaceStyle.entries.size]
        fun save() {
            val name = field.text.toString().trim()
            if (name.isEmpty()) {
                error.setText(R.string.aeri_bookmark_name_required)
                return
            }
            val target = current.target
            val created = when (current.operation) {
                Operation.NEW_SPACE -> bookmarks.newContainer(null, name, chosenStyle.name)
                Operation.NEW_FOLDER -> bookmarks.newContainer(target?.id ?: location.id, name)
                else -> null
            }
            val saved = created != null || (current.operation == Operation.RENAME &&
                target != null && bookmarks.rename(target.id, name))
            if (!saved) {
                error.setText(R.string.aeri_bookmarks_save_failed)
                return
            }
            hideKeyboard()
            editor = null
            if (created?.isSpace == true && draft == null) onSelectSpace(created.id)
            if (created != null && !created.isSpace && draft == null && moving == null) {
                created.parent?.let(expanded::add)
                render()
            } else navigate(created ?: bookmarks.find(location.id) ?: bookmarks.home,
                if (created != null) 1 else 0)
        }
        form.addView(field, LinearLayout.LayoutParams(MATCH_PARENT, dp(56)))
        if (current.operation == Operation.NEW_SPACE) {
            form.addView(stylePicker(chosenStyle) { chosenStyle = it }, wide().apply { topMargin = dp(12) })
        }
        form.addView(error, wide())
        form.addView(action(activity.getString(R.string.aeri_save_bookmark_name), Icon.CHECK, true, ::save),
            wide().apply { topMargin = dp(12) })
        field.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            save()
            true
        }
    }

    private fun showOptions(target: Entry?, adding: Boolean = false) {
        if (closed || closing || options != null) return
        lateinit var sheet: AeriModalSheet
        var selection: (() -> Unit)? = null
        sheet = AeriModalSheet(activity, R.string.aeri_bookmark_actions) {
            if (options === sheet) options = null
            if (!closed && !closing) selection?.invoke()
        }
        sheet.body.setPadding(dp(16), dp(16), dp(16), dp(16))
        val container = target ?: location
        sheet.body.addView(AeriUi.text(activity, 20f).apply {
            text = label(container)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(4), dp(12))
        }, wide())
        fun option(label: Int, icon: Icon, run: () -> Unit) {
            sheet.body.addView(action(activity.getString(label), icon, false) {
                if (selection == null) {
                    selection = run
                    sheet.dismiss()
                }
            }, wide().apply { bottomMargin = dp(6) })
        }
        if (adding) {
            option(R.string.aeri_new_tab, Icon.TABS) {
                dismissThen(onNewTab)
            }
            option(R.string.aeri_new_bookmark_folder, Icon.FOLDER) { edit(Editor(Operation.NEW_FOLDER)) }
            option(R.string.aeri_new_bookmark_space, Icon.PLUS) { edit(Editor(Operation.NEW_SPACE)) }
        } else if (target == null && draft == null) {
            if (container.isSpace) option(R.string.aeri_space_change_icon, SpaceStyle.of(container).icon) {
                chooseStyle(container)
            }
            option(R.string.aeri_import_bookmarks, Icon.DOWNLOAD) { importBookmarks(container.id) }
            if (bookmarks.spaces().size > 1) option(R.string.aeri_move_current_tab, Icon.TABS) {
                movingTab = true
                tabMoveOrigin = location.id
                navigate(location, 1)
            }
        }
        if (target == null && draft != null) {
            option(R.string.aeri_new_bookmark_space, Icon.PLUS) { edit(Editor(Operation.NEW_SPACE)) }
        }
        if (!adding && !container.isSpace && container.url == null && draft == null) {
            option(R.string.aeri_new_bookmark_folder, Icon.FOLDER) { edit(Editor(Operation.NEW_FOLDER, container)) }
            option(R.string.aeri_import_bookmarks, Icon.DOWNLOAD) { importBookmarks(container.id) }
        }
        if (!adding && container != bookmarks.home) {
            option(R.string.aeri_rename_bookmark, Icon.FIND) { edit(Editor(Operation.RENAME, container)) }
            if (!container.isSpace && draft == null) {
                option(R.string.aeri_move_bookmark, Icon.FORWARD) {
                    moving = container
                    navigate(container.parent?.let(bookmarks::find) ?: bookmarks.home, 1)
                }
            }
            if (draft == null) {
                option(R.string.aeri_remove_bookmark, Icon.DELETE) { edit(Editor(Operation.REMOVE, container)) }
            }
        }
        if (sheet.body.childCount > 1 && sheet.show()) options = sheet
    }

    private fun importBookmarks(parent: String) {
        if (importing) return
        importing = true
        val picker = files.chooseFile(false, false) { uri ->
            if (uri == null) {
                importing = false
                return@chooseFile
            }
            work.launch {
                importMessage = activity.getString(R.string.aeri_bookmarks_importing)
                if (editor == null) render()
                val loaded = try {
                    withContext(Dispatchers.IO) { AeriPinsFile.readBookmarks(activity.contentResolver, uri) }
                } catch (_: IOException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
                val result = loaded?.let { bookmarks.importInto(parent, it) }
                importMessage = when {
                    result == null -> activity.getString(R.string.aeri_bookmarks_import_failed)
                    result.reachedLimit -> activity.resources.getQuantityString(R.plurals.aeri_bookmarks_import_limit,
                        result.added, result.added)
                    result.added == 0 -> activity.getString(R.string.aeri_bookmarks_import_empty)
                    else -> activity.resources.getQuantityString(R.plurals.aeri_bookmarks_imported,
                        result.added, result.added)
                }
                importing = false
                if (editor == null) render()
            }
        }
        if (!picker) {
            importing = false
            importMessage = activity.getString(R.string.aeri_pins_picker_unavailable)
            render()
        }
    }

    private fun hideKeyboard() {
        hostWindow?.let { WindowCompat.getInsetsController(it, root).hide(WindowInsetsCompat.Type.ime()) }
    }

    private fun label(item: Entry): String = if (item.id == AeriBookmarks.HOME_ID) {
        activity.getString(R.string.aeri_bookmark_home)
    } else item.title

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun wide() = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    private fun dp(value: Int) = AeriUi.dp(activity, value)

    private fun action(label: String, icon: Icon?, emphasized: Boolean, click: () -> Unit) =
        AeriUi.text(activity, 14f).apply {
            text = label
            gravity = Gravity.CENTER
            minHeight = dp(AeriUi.TARGET)
            background = AeriUi.ripple(activity, if (emphasized) AeriUi.PILL else AeriUi.GROUP, 14)
            setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
            if (icon != null) {
                val drawable = AeriUi.icon(activity, icon, 18)
                drawable.setBounds(0, 0, dp(20), dp(20))
                setCompoundDrawablesRelative(drawable, null, null, null)
                compoundDrawablePadding = dp(8)
            }
            isFocusable = true
            setOnClickWithHaptic { click() }
        }

    private inner class BookmarkRows : ListAdapter<Row, BookmarkRow>(object : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(old: Row, new: Row) = old.item.id == new.item.id
        override fun areContentsTheSame(old: Row, new: Row) = old == new
    }) {
        override fun onViewRecycled(holder: BookmarkRow) = holder.recycle()
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = BookmarkRow()
        override fun onBindViewHolder(holder: BookmarkRow, position: Int) = holder.bind(getItem(position))
    }

    private inner class BookmarkRow : RecyclerView.ViewHolder(LinearLayout(activity)) {
        private val row = itemView as LinearLayout
        private var entry: Entry? = null
        private val glyph = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val letter = AeriUi.text(activity, 13f).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val name = AeriUi.text(activity, 16f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val count = AeriUi.text(activity, 12f, AeriUi.MUTED).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        private val arrow = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        init {
            row.layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            row.gravity = Gravity.CENTER_VERTICAL
            row.minimumHeight = dp(AeriUi.TARGET)
            row.isFocusable = true
            row.addView(FrameLayout(activity).apply {
                addView(letter, FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER))
                addView(glyph, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }, LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(10) })
            row.addView(name, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(count, LinearLayout.LayoutParams(dp(24), MATCH_PARENT))
            row.addView(arrow, LinearLayout.LayoutParams(dp(24), dp(24)))
            row.setOnClickWithHaptic {
                if (closed || closing || row.parent !== list) return@setOnClickWithHaptic
                val item = entry ?: return@setOnClickWithHaptic
                val url = item.url
                when {
                    url != null -> {
                        openBookmark(url, row)
                    }
                    draft != null || moving != null -> navigate(item, 1)
                    else -> {
                        if (!expanded.remove(item.id)) expanded.add(item.id)
                        bookmarks.saveExpandedFolders(expanded)
                        render()
                    }
                }
            }
        }

        fun recycle() {
            arrow.animate().cancel()
            entry = null
        }

        fun bind(model: Row) {
            val item = model.item
            val sameFolder = item.url == null && entry?.id == item.id
            entry = item
            val folder = item.url == null
            val browsing = draft == null && moving == null
            row.setPaddingRelative(dp(12 + minOf(3, model.depth) * 8), dp(4), dp(8), dp(4))
            name.text = item.title
            name.typeface = Typeface.create(if (folder) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            count.text = folderCountFormat.format(model.count)
            count.visibility = if (folder && browsing && !model.expanded && model.count > 0) View.VISIBLE else View.GONE
            arrow.visibility = if (folder) View.VISIBLE else View.GONE
            arrow.imageTintList = ColorStateList.valueOf(AeriUi.color(activity, AeriUi.MUTED))
            arrow.setImageDrawable(AeriUi.icon(activity, Icon.DOWN, 16))
            val angle = if (model.expanded) 0f else if (row.layoutDirection == View.LAYOUT_DIRECTION_RTL) 90f else -90f
            arrow.animate().cancel()
            if (sameFolder && arrow.rotation != angle && ValueAnimator.areAnimatorsEnabled()) {
                arrow.animate().rotation(angle).setDuration(195).start()
            } else arrow.rotation = angle
            row.setOnLongClickListener(if (browsing) View.OnLongClickListener {
                showOptions(item)
                true
            } else null)
            row.isLongClickable = browsing
            ViewCompat.setStateDescription(row, if (!folder || !browsing) null else activity.getString(
                if (model.expanded) R.string.aeri_bookmark_folder_expanded else R.string.aeri_bookmark_folder_collapsed,
            ))
            val r = dp(AeriUi.PAGE_INFO_RADIUS).toFloat()
            val top = if (model.roundTop) r else 0f
            val bottom = if (model.roundBottom) r else 0f
            (row.layoutParams as RecyclerView.LayoutParams).apply {
                bottomMargin = if (model.roundBottom) dp(8) else 0
            }
            row.background = if (model.roundTop || model.depth > 0) {
                AeriUi.surface(activity, AeriUi.GROUP, 0).apply {
                    cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
                }
            } else null
            row.foreground = AeriUi.ripple(activity, Color.TRANSPARENT, 12)
            val url = item.url?.let(::GURL)
            glyph.setImageDrawable(if (folder) AeriUi.icon(activity,
                if (model.expanded) Icon.FOLDER_OPEN else Icon.FOLDER_SOLID, 23).apply { setTint(AeriUi.color(activity, AeriUi.MUTED)) }
                else null)
            glyph.scaleType = if (folder) ImageView.ScaleType.CENTER_INSIDE else ImageView.ScaleType.FIT_CENTER
            val inset = if (folder) 0 else dp(2)
            glyph.setPadding(inset, inset, inset, inset)
            letter.visibility = View.GONE
            if (url == null) return
            val host = url.host.removePrefix("www.")
            val bundled = when (host) {
                "seriouseats.com" -> R.drawable.aeri_favicon_seriouseats
                "bbcgoodfood.com" -> R.drawable.aeri_favicon_bbcgoodfood
                "wikipedia.org" -> R.drawable.aeri_favicon_wikipedia
                "developer.mozilla.org" -> R.drawable.aeri_favicon_mdn
                "musicbrainz.org" -> R.drawable.aeri_favicon_musicbrainz
                "openstreetmap.org" -> R.drawable.aeri_favicon_openstreetmap
                else -> 0
            }
            if (bundled != 0) {
                glyph.setImageResource(bundled)
            } else {
                letter.text = (host.firstOrNull { it.isLetter() } ?: item.title.firstOrNull())?.uppercaseChar()?.toString()
                letter.setTextColor(AeriUi.color(activity, AeriUi.TEXT))
                letter.background = AeriUi.surface(activity, AeriUi.FIELD, 6)
                letter.visibility = View.VISIBLE
            }
            fun showIcon(bitmap: Bitmap?) {
                if (bitmap == null || closed || entry?.id != item.id) return
                letter.visibility = View.GONE
                glyph.setImageBitmap(bitmap)
            }
            val onMiss = Runnable {
                if (!closed && entry?.id == item.id && bundled == 0 && url.scheme == "https") {
                    val origin = url.origin.spec
                    val pending = originIcons.get(origin) ?: work.async {
                        iconRequests.withPermit { AeriResearch.bookmarkFavicon(origin) }
                    }.also { originIcons.put(origin, it) }
                    work.launch { showIcon(pending.await()) }
                }
            }
            val session = faviconSession.value
            if (session != null) session.loadFavicon(url, dp(22), onMiss, Callback(::showIcon)) else onMiss.run()
        }
    }

}

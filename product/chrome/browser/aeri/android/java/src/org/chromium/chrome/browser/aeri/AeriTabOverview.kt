// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.BitmapDrawable
import android.text.TextUtils
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.core.graphics.ColorUtils
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import org.chromium.base.Callback
import org.chromium.base.supplier.ObservableSuppliers
import org.chromium.chrome.browser.aeri.AeriUi.Icon
import org.chromium.chrome.browser.aeri.BrowserController.BrowserState
import org.chromium.chrome.browser.aeri.BrowserController.BrowserTabId
import org.chromium.chrome.browser.tab.Tab
import org.chromium.chrome.browser.tab.TabObserver
import org.chromium.components.tabs.TabAlert
import org.chromium.components.embedder_support.util.UrlUtilities
import org.chromium.url.GURL
import kotlin.math.roundToInt

/** Empty and Tabs share one modal surface over the current Chromium layout. */
internal class AeriTabOverview(
    private val activity: Activity,
    private val host: AeriToolbar.OverviewActions,
    private val initiallyFocused: Int?,
    private val enterFrame: AeriPageCapture.Frame?,
    private var enterFloatingBar: AeriPageCapture.Frame?,
    private val previewFor: (Int) -> Bitmap?,
    private val captureBar: () -> BarSnapshot?,
    private val onCarouselReady: (Int) -> Unit,
    onSearch: () -> Unit,
    onDictate: () -> Boolean,
    private val onBookmarks: (Boolean) -> AeriBookmarkLibrary?,
    onHistory: () -> Unit,
    onConversations: () -> Unit,
    onReadLater: () -> Unit,
    onRecentlyClosed: () -> Unit,
    onDownloads: () -> Unit,
    onSettings: () -> Unit,
    onCloseAll: () -> Unit,
    private val privateModeAvailable: Boolean,
    private val onPrivateMode: (Boolean) -> Unit,
    private val onBack: () -> Unit,
    private val onSelect: (BrowserTabId) -> Boolean,
    private val onClose: (BrowserTabId) -> Unit,
    private val onDismissed: (AeriTabOverview) -> Unit,
) {
    sealed interface BarSnapshot {
        data class Docked(val bitmap: Bitmap?) : BarSnapshot
        data class Floating(val frame: AeriPageCapture.Frame) : BarSnapshot
    }

    private var privateMode = false
    private val privateToggle = AeriUi.button(activity, Icon.EYES, R.string.aeri_enter_incognito) {
        if (!transitioning) onPrivateMode(!privateMode)
    }
    private val privateTitle = AeriUi.text(activity, 17f).apply {
        setText(R.string.aeri_incognito_title)
        gravity = Gravity.CENTER_VERTICAL
        isAccessibilityHeading = true
        visibility = View.GONE
    }
    private val downloads = AeriUi.button(activity, Icon.DOWNLOAD, R.string.aeri_downloads, onClick = onDownloads)
    private val settings = AeriUi.button(activity, Icon.SETTINGS, R.string.aeri_settings, onClick = onSettings)

    private val dialog = AeriUi.dialog(activity).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setOnDismissListener { onDismissed(this@AeriTabOverview) }
        setCanceledOnTouchOutside(false)
    }
    private val root = FrameLayout(activity)
    private val body = FrameLayout(activity).apply {
        clipChildren = false
        clipToPadding = false
    }
    private val backdrop = object : FrameLayout(activity) {
        private val page = View(activity)
        val status = View(activity)
        private val privatePage = AeriUi.incognitoBackdrop()
        private val privateStatus = AeriUi.incognitoBackdrop()
        var statusInset = 0
            set(value) {
                if (field == value) return
                field = value
                clipRegions()
            }

        init {
            addView(page, LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(status, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        fun applyAppearance() {
            page.background = LayerDrawable(arrayOf(AeriUi.backdrop(activity), privatePage))
            status.background = LayerDrawable(arrayOf(AeriUi.backdrop(activity), privateStatus))
        }

        fun setPrivateProgress(fraction: Float) {
            val alpha = (255 * fraction).toInt()
            privatePage.alpha = alpha
            privateStatus.alpha = alpha
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            clipRegions()
        }

        private fun clipRegions() {
            // Both pieces use the full-height gradient, including across the status inset.
            page.clipBounds = Rect(0, statusInset, width, height)
            status.clipBounds = Rect(0, 0, width, statusInset)
        }
    }
    private var pageUsesDarkIcons = false
    private var darkStatusIcons: Boolean? = null
    private val emptyBookmarkGlyph = AeriUi.icon(activity, Icon.BOOKMARK, 20).apply {
        setBounds(0, 0, dp(22), dp(22))
    }
    private val emptyBookmarks = AeriUi.text(activity, 16f).apply {
        setText(R.string.aeri_bookmarks)
        setPaddingRelative(dp(16), 0, dp(16), 0)
        minHeight = dp(AeriUi.TARGET)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setCompoundDrawablesRelative(emptyBookmarkGlyph, null, null, null)
        compoundDrawablePadding = dp(6)
        isFocusable = true
        setOnClickWithHaptic { if (!transitioning) onBookmarks(false) }
    }
    private val bookmarks = AeriUi.button(activity, Icon.BOOKMARK, R.string.aeri_bookmarks) {
        if (!transitioning) onBookmarks(false)
    }.apply {
        visibility = View.GONE
        tooltipText = contentDescription
    }
    private val emptyLabel = AeriUi.text(activity, 18f, AeriUi.MUTED).apply {
        setText(R.string.aeri_no_open_tabs)
        gravity = Gravity.CENTER
    }
    private val emptyGlow = View(activity).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val emptyState = FrameLayout(activity).apply {
        visibility = View.GONE
        addView(emptyGlow, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(emptyLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(emptyBookmarks, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                topMargin = dp(10)
            })
        }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER).apply {
            marginStart = dp(AeriUi.MARGIN)
            marginEnd = dp(AeriUi.MARGIN)
        })
    }
    private val readLater = AeriUi.button(activity, Icon.READER, R.string.aeri_read_later, onClick = onReadLater)
    private val history = AeriUi.button(activity, Icon.HISTORY, R.string.aeri_history, onClick = onHistory)
    private val conversations = AeriUi.conversationsButton(activity, onConversations)
    private val recentlyClosed = AeriUi.button(
        activity, Icon.RELOAD, R.string.aeri_recently_closed, onClick = onRecentlyClosed,
    )
    private val shortcuts = object : LinearLayout(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val visibleCount = (0 until childCount).count { getChildAt(it).visibility != View.GONE }
            val target = dp(AeriUi.TARGET)
            val width = if (visibleCount == 0 || MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                target
            } else {
                minOf(target, MeasureSpec.getSize(widthMeasureSpec) / visibleCount)
            }
            for (index in 0 until childCount) getChildAt(index).layoutParams.width = width
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }.apply {
        for (button in listOf(bookmarks, recentlyClosed, readLater, history, privateToggle)) {
            addView(button, LinearLayout.LayoutParams(dp(AeriUi.TARGET), MATCH_PARENT))
        }
    }
    private val header = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(privateTitle, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        addView(shortcuts, LinearLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
    }
    private val controls = FrameLayout(activity)
    private val chromeMotionViews = listOf(header, controls, emptyLabel, emptyBookmarks, emptyGlow)
    private val chromeMotionCurve = AeriUi.sheetOpeningMotion()
    private val bookmarkGlyph = AeriUi.icon(activity, Icon.BOOKMARK, 20)
    private var bookmarkLayout: OneShotPreDrawListener? = null
    private var bookmarkMove: ValueAnimator? = null
    private val add = AeriUi.button(activity, Icon.PLUS, R.string.aeri_new_tab, AeriUi.PILL, onSearch)
    private val closeAll = LinearLayout(activity).apply {
        gravity = Gravity.CENTER
        setPaddingRelative(dp(14), 0, dp(16), 0)
        isFocusable = true
        contentDescription = activity.getString(R.string.aeri_close_all_tabs)
        val icon = ImageView(activity).apply {
            setImageDrawable(AeriUi.icon(activity, Icon.CLOSE_ALL, 18))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(8) })
        addView(AeriUi.text(activity, 14f).apply {
            setText(R.string.aeri_close_all_tabs)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        setOnClickWithHaptic { if (!transitioning) onCloseAll() }
    }
    private val motion = AeriTabMotion(activity).apply { visibility = View.INVISIBLE }
    private val snackbarHost = FrameLayout(activity)
    private val snackbarBottomMargin = ObservableSuppliers.createNonNull(dp(AeriUi.STRIP_HEIGHT))
    private var snackbarAnchored = false
    private val strip = FrameLayout(activity).apply {
        setBackgroundColor(AeriUi.color(activity, AeriUi.SURFACE))
        visibility = View.INVISIBLE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val stripImage = ImageView(activity).apply { scaleType = ImageView.ScaleType.FIT_XY }
    private val floatingStrip = ImageView(activity).apply {
        scaleType = ImageView.ScaleType.MATRIX
        visibility = View.INVISIBLE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private var floatingStripHeight = 0
    private var stripHeight = dp(AeriUi.STRIP_HEIGHT)
    private val list = RecyclerView(activity)
    private val modeMotion = AeriUi.BrowsingModeMotion(::renderModeFrame)
    private var regularSurface = AeriUi.color(activity, AeriUi.SURFACE)
    private var regularIcon = AeriUi.color(activity, AeriUi.TEXT)
    private val layout = LinearLayoutManager(activity, RecyclerView.HORIZONTAL, false)
    private val snap = PagerSnapHelper()
    private val cards = Cards()
    private val cardAnimator = object : DefaultItemAnimator() {
        override fun animateRemove(holder: RecyclerView.ViewHolder): Boolean {
            // ItemTouchHelper already animated the removed card out of the window.
            dispatchRemoveFinished(holder)
            return false
        }
    }.apply {
        supportsChangeAnimations = false
        moveDuration = 250L
        addDuration = 0L
    }
    private var cardWidth = 0
    private var previewHeight = 0
    private var pendingFocus = initiallyFocused
    private var showingEmpty = false
    private var disposed = false
    private var carouselReady = false
    private var focusScheduled = false
    private var transitioning = false
    private var animateEntry = initiallyFocused != null &&
        ValueAnimator.areAnimatorsEnabled()
    private class Exit(val id: BrowserTabId, val card: Card?)
    private var activeTab: BrowserTabId? = null
    private var backExit: Exit? = null
    private val swipe = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.UP) {
        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ) = false

        override fun getSwipeDirs(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
        ) = if (transitioning) 0 else ItemTouchHelper.UP

        override fun getSwipeThreshold(viewHolder: RecyclerView.ViewHolder): Float =
            0.22f * viewHolder.itemView.height / list.height.coerceAtLeast(1)

        override fun getSwipeEscapeVelocity(defaultValue: Float) = defaultValue * 0.75f

        override fun getAnimationDuration(
            recyclerView: RecyclerView, animationType: Int, animateDx: Float, animateDy: Float,
        ): Long = if (animationType == ItemTouchHelper.ANIMATION_TYPE_SWIPE_SUCCESS) 110L
            else super.getAnimationDuration(recyclerView, animationType, animateDx, animateDy)

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
            val id = BrowserTabId(viewHolder.itemId.toInt())
            val before = cards.currentList
            val position = before.indexOf(id)
            if (position >= 0 && focusId() == id.value) {
                pendingFocus = (before.getOrNull(position - 1) ?: before.getOrNull(position + 1))?.value
            }
            onClose(id)
            list.post {
                val position = cards.currentList.indexOf(id)
                if (!disposed && position >= 0 && host.findTab(id.value)?.isClosing == false) {
                    // The model can decline a close (for example, a canceled confirmation).
                    pendingFocus = null
                    restoreSwipedCard(position)
                }
            }
        }
    })

    init {
        applyAppearance()
        root.addView(backdrop, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(body, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        strip.addView(stripImage, FrameLayout.LayoutParams(MATCH_PARENT, dp(AeriUi.STRIP_HEIGHT)))
        root.addView(strip, FrameLayout.LayoutParams(MATCH_PARENT, stripHeight, Gravity.BOTTOM))
        root.addView(motion, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(floatingStrip, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(snackbarHost, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (animateEntry) {
            backdrop.alpha = 0f
            body.alpha = 0f
            backdrop.status.alpha = 0f
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            backdrop.statusInset = safe.top
            body.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            val height = dp(AeriUi.STRIP_HEIGHT) + safe.bottom
            if (stripHeight != height) {
                stripHeight = height
                snackbarBottomMargin.set(height)
                strip.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, height, Gravity.BOTTOM)
            }
            insets
        }
        val stage = object : FrameLayout(activity) {
            private var carouselWidth = 0
            private var carouselHeight = 0

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = MeasureSpec.getSize(widthMeasureSpec)
                val height = MeasureSpec.getSize(heightMeasureSpec)
                if (width > 0 && height > 0 && (width != carouselWidth || height != carouselHeight)) {
                    carouselWidth = width
                    carouselHeight = height
                    // Bind the first set of cards at their final size, before RecyclerView lays them out.
                    sizeCards(width, height)
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply { clipChildren = false }
        body.addView(stage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
            bottomMargin = dp(AeriUi.STRIP_HEIGHT)
        })
        list.layoutManager = layout
        list.adapter = cards
        list.clipChildren = false
        list.clipToPadding = false
        list.overScrollMode = View.OVER_SCROLL_NEVER
        list.itemAnimator = null
        list.contentDescription = activity.getString(R.string.aeri_show_tabs)
        swipe.attachToRecyclerView(list)
        list.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            private var towardEnd = 1
            private var atEnd = false
            private var startX = 0f
            private var startY = 0f
            private var library: AeriBookmarkLibrary? = null

            override fun onInterceptTouchEvent(view: RecyclerView, event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    towardEnd = if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
                    atEnd = !transitioning && bookmarks.isShown &&
                        view.scrollState == RecyclerView.SCROLL_STATE_IDLE && !view.canScrollHorizontally(towardEnd)
                    startX = event.rawX
                    startY = event.y
                }
                if (!atEnd || event.actionMasked != MotionEvent.ACTION_MOVE) return false
                val distance = (startX - event.rawX) * towardEnd
                if (distance <= dp(16) || distance <= kotlin.math.abs(event.y - startY) * 1.4f) return false
                library = onBookmarks(true) ?: return false
                return true
            }

            override fun onTouchEvent(view: RecyclerView, event: MotionEvent) {
                val drawer = library ?: return
                val distance = (startX - event.rawX) * towardEnd
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> drawer.dragOpen(distance)
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                        val fast = distance / (event.eventTime - event.downTime).coerceAtLeast(1) > view.width * .0008f
                        drawer.settleDrag(event.actionMasked == MotionEvent.ACTION_UP &&
                            (distance > view.width * .25f || (distance > dp(35) && fast)))
                        library = null
                        atEnd = false
                    }
                }
            }
        })
        stage.addView(list, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        stage.addView(emptyState, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        stage.addView(closeAll, FrameLayout.LayoutParams(WRAP_CONTENT, dp(AeriUi.TARGET),
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(8) })
        body.addView(header, FrameLayout.LayoutParams(MATCH_PARENT, dp(AeriUi.TARGET), Gravity.TOP).apply {
            marginStart = dp(AeriUi.MARGIN)
            marginEnd = dp(AeriUi.MARGIN)
        })
        body.addView(controls, FrameLayout.LayoutParams(MATCH_PARENT, dp(AeriUi.STRIP_HEIGHT), Gravity.BOTTOM))
        AeriUi.setDictationAction(add, onDictate)
        controls.addView(downloads, secondary(Gravity.START).apply { marginStart = dp(AeriUi.MARGIN) })
        controls.addView(conversations, secondary(Gravity.END).apply { marginEnd = dp(AeriUi.MARGIN + AeriUi.TARGET) })
        controls.addView(settings, secondary(Gravity.END).apply { marginEnd = dp(AeriUi.MARGIN) })
        controls.addView(add, FrameLayout.LayoutParams(dp(80), dp(AeriUi.TARGET), Gravity.CENTER))
        dialog.setContentView(root)
        dialog.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                if (!showingEmpty && !transitioning) {
                    backExit = activeTab?.let { startExit(it, findCard(it)) }
                }
            }

            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (backExit != null) motion.seek(backEvent.progress)
            }

            override fun handleOnBackCancelled() {
                val exit = backExit ?: return
                backExit = null
                motion.settle(0f, 180L) {
                    exit.card?.setPreviewAlpha(1f)
                    finishEntry()
                }
            }

            override fun handleOnBackPressed() {
                val exit = backExit
                if (exit != null) {
                    backExit = null
                    commitExit(exit)
                } else if (!transitioning) {
                    if (showingEmpty || activeTab == null) {
                        if (privateMode) onPrivateMode(false)
                        else activity.moveTaskToBack(true)
                    } else {
                        val selected = activeTab?.let { startExit(it, findCard(it)) }
                        if (selected != null) commitExit(selected) else onBack()
                    }
                }
            }
        })
    }

    val previewTab get() = activeTab?.takeUnless { showingEmpty }

    fun spaceImage(): Bitmap? = previewTab?.let { findCard(it)?.image() ?: previewFor(it.value) }

    fun spaceOrigin(): Rect? = previewTab?.let(::findCard)?.bounds()?.apply {
        offset(-body.translationX.toInt(), 0)
    }

    fun attachSpaces(view: View, callback: OnBackPressedCallback): Window? {
        val window = dialog.window ?: return null
        finishBookmarkMove()
        dialog.onBackPressedDispatcher.addCallback(callback)
        body.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        root.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        return window
    }

    private var drawerCard: Card? = null

    fun moveForSpaces(fraction: Float, previewDrawn: Boolean) {
        val sign = if (root.layoutDirection == View.LAYOUT_DIRECTION_RTL) 1 else -1
        body.translationX = sign * root.width * fraction
        val selected = if (fraction > 0f && previewDrawn) activeTab?.let(::findCard) else null
        if (drawerCard !== selected) drawerCard?.setPreviewAlpha(1f)
        drawerCard = selected
        selected?.setPreviewAlpha(0f)
    }

    fun revealBehindBookmarks() {
        body.visibility = View.INVISIBLE
        backdrop.visibility = View.INVISIBLE
        hideStrip()
        motion.clear()
    }

    fun detachSpaces(view: View) {
        root.removeView(view)
        moveForSpaces(0f, false)
        body.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    fun applyAppearance() {
        regularSurface = AeriUi.color(activity, AeriUi.SURFACE)
        regularIcon = AeriUi.color(activity, AeriUi.TEXT)
        backdrop.applyAppearance()
        renderModeFrame(modeMotion.progress)
        add.background = AeriUi.ripple(activity, AeriUi.barPill(activity, privateMode), 26)
        add.imageTintList = ColorStateList.valueOf(
            if (privateMode) AeriUi.INCOGNITO_ICON else AeriUi.onPill(activity),
        )
        privateTitle.setTextColor(AeriUi.INCOGNITO_ICON)
        privateToggle.background = AeriUi.ripple(
            activity, if (privateMode) AeriUi.INCOGNITO_FIELD else Color.TRANSPARENT, 24,
        )
        closeAll.background = AeriUi.ripple(activity, AeriUi.FIELD, 24)
        emptyBookmarks.background = AeriUi.ripple(activity, ColorUtils.setAlphaComponent(regularIcon, 0x24), 16)
        emptyBookmarks.setTextColor(regularIcon)
        emptyBookmarks.compoundDrawableTintList = ColorStateList.valueOf(regularIcon)
        emptyLabel.setTextColor(AeriUi.color(activity, AeriUi.MUTED))
        emptyGlow.background = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = dp(158).toFloat()
            colors = intArrayOf(ColorUtils.setAlphaComponent(AeriUi.accent(activity), 0x20), Color.TRANSPARENT)
        }
        bookmarks.setImageDrawable(AeriUi.icon(activity, Icon.BOOKMARK, 20))
        recentlyClosed.setImageDrawable(AeriUi.icon(activity, Icon.RELOAD, 20))
        readLater.setImageDrawable(AeriUi.icon(activity, Icon.READER, 20))
        history.setImageDrawable(AeriUi.icon(activity, Icon.HISTORY, 20))
        styleShortcuts()
    }

    private fun styleShortcuts() {
        shortcuts.background = if (!privateMode) {
            AeriUi.surface(activity, ColorUtils.setAlphaComponent(regularIcon, 0x14), 26).apply {
                setStroke(dp(1), ColorUtils.setAlphaComponent(regularIcon, 0x13))
            }
        } else null
    }

    private fun layoutHeader() {
        header.gravity = if (privateMode) Gravity.CENTER_VERTICAL else Gravity.CENTER
        val params = header.layoutParams as FrameLayout.LayoutParams
        params.topMargin = if (privateMode) 0 else dp(4)
        header.layoutParams = params
    }

    private fun revealChrome(includeBars: Boolean, morphing: Boolean = false, movingBookmark: Boolean = false) {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        if (includeBars) {
            slideIn(header, offset = -14, delay = 0)
            if (!morphing) slideIn(controls, offset = 22, delay = 55)
        }
        if (privateMode) return
        if (showingEmpty) {
            slideIn(emptyGlow, offset = 0, delay = 25)
            slideIn(emptyLabel, offset = 12, delay = 35)
            if (!movingBookmark) slideIn(emptyBookmarks, offset = 20, delay = 65)
        }
    }

    private fun positionInRoot(view: View): IntArray {
        val origin = IntArray(2).also(root::getLocationInWindow)
        return IntArray(2).also {
            view.getLocationInWindow(it)
            it[0] -= origin[0]
            it[1] -= origin[1]
        }
    }

    private fun moveBookmarkToEmptyState() {
        val (left, top) = positionInRoot(bookmarks)
        val startX = left + bookmarks.width / 2f
        val startY = top + bookmarks.height / 2f
        val rtl = shortcuts.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val rowOffset = bookmarks.width / 2f * if (rtl) -1 else 1
        val startSize = minOf(dp(20), bookmarks.width)
        emptyBookmarks.alpha = 0f
        emptyBookmarkGlyph.alpha = 0
        shortcuts.translationX = rowOffset

        // The destination is measured when Empty is laid out, including the localized label.
        bookmarkLayout = OneShotPreDrawListener.add(root) {
            bookmarkLayout = null
            val (targetLeft, targetTop) = positionInRoot(emptyBookmarks)
            val endSize = emptyBookmarkGlyph.bounds.width()
            val endX = targetLeft + if (emptyBookmarks.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                emptyBookmarks.width - emptyBookmarks.paddingRight - endSize / 2f
            } else emptyBookmarks.paddingLeft + endSize / 2f
            val endY = targetTop + emptyBookmarks.height / 2f
            bookmarkGlyph.setTint(regularIcon)
            root.overlay.add(bookmarkGlyph)
            bookmarkMove = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 360L
                interpolator = chromeMotionCurve
                addUpdateListener {
                    val t = it.animatedFraction
                    val x = startX + (endX - startX) * t * (2f - t)
                    val y = startY + (endY - startY) * t
                    val radius = (startSize + (endSize - startSize) * t) / 2f
                    bookmarkGlyph.setBounds((x - radius).roundToInt(), (y - radius).roundToInt(),
                        (x + radius).roundToInt(), (y + radius).roundToInt())
                    root.invalidate()
                    shortcuts.translationX = rowOffset * (1f - t)
                    emptyBookmarks.alpha = ((t - .55f) / .45f).coerceIn(0f, 1f)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = finishBookmarkMove()
                })
                start()
            }
        }
    }

    private fun finishBookmarkMove() {
        bookmarkLayout?.removeListener()
        bookmarkLayout = null
        bookmarkMove?.apply {
            removeAllListeners()
            cancel()
        }
        bookmarkMove = null
        root.overlay.remove(bookmarkGlyph)
        emptyBookmarkGlyph.alpha = 255
        emptyBookmarks.alpha = 1f
        shortcuts.translationX = 0f
    }

    private fun slideIn(view: View, offset: Int, delay: Long) {
        view.animate().cancel()
        view.translationY = dp(offset).toFloat()
        view.alpha = 0f
        view.animate().translationY(0f).alpha(1f).setStartDelay(delay).setDuration(250L)
            .setInterpolator(chromeMotionCurve).start()
    }

    private fun resetChromeMotion() {
        finishBookmarkMove()
        for (view in chromeMotionViews) {
            view.animate().cancel()
            view.translationY = 0f
            view.alpha = 1f
        }
    }

    private fun renderModeFrame(fraction: Float) {
        backdrop.setPrivateProgress(fraction)
        strip.setBackgroundColor(ColorUtils.blendARGB(regularSurface, AeriUi.INCOGNITO_SURFACE, fraction))
        privateToggle.imageTintList =
            ColorStateList.valueOf(ColorUtils.blendARGB(regularIcon, AeriUi.INCOGNITO_ICON, fraction))
        privateTitle.translationY = dp(10) * (1f - fraction)
        privateTitle.alpha = fraction
        // Regular cards enter only after the private model has been cleared.
        val offset = if (root.layoutDirection == View.LAYOUT_DIRECTION_RTL) -dp(28) else dp(28)
        val delta = if (privateMode) 1f - fraction else -fraction
        list.translationX = offset * delta
        list.alpha = 1f - 0.46f * kotlin.math.abs(delta)
    }

    @Suppress("DEPRECATION") // Older Android releases still draw the system bar backgrounds.
    fun show() {
        val window = dialog.window ?: return
        window.setBackgroundDrawable(AeriUi.surface(activity, Color.TRANSPARENT, 0))
        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setWindowAnimations(0)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
        dialog.show()
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        host.setSnackbarHost(snackbarHost, snackbarBottomMargin)
        snackbarAnchored = true
        readPageStatusIcons()
        updateStatusBackdrop(if (animateEntry) 0f else 1f)
        WindowCompat.getInsetsController(window, root).isAppearanceLightNavigationBars = false
        ViewCompat.requestApplyInsets(root)
    }

    private var renderedSpace: String? = null

    fun render(state: BrowserState.Ready, empty: Boolean, space: String) {
        if (disposed) return
        val incognito = state.mode == BrowserController.BrowserMode.INCOGNITO
        val modeChanged = privateMode != incognito
        if (modeChanged) {
            resetChromeMotion()
            privateMode = incognito
            pendingFocus = null
            finishEntry()
            cards.submitList(null)
            AeriUi.syncDialogPrivacy(activity, dialog.window, incognito)
            applyAppearance()
        }
        val firstRender = renderedSpace == null
        val spaceChanged = !incognito && renderedSpace?.let { it != space } == true
        val becameEmpty = empty && !showingEmpty
        val movingBookmark = becameEmpty && !spaceChanged && !transitioning && bookmarks.isShown &&
            bookmarks.width > 0 && ValueAnimator.areAnimatorsEnabled()
        if (!empty && showingEmpty) finishBookmarkMove()
        if (movingBookmark) moveBookmarkToEmptyState()
        renderedSpace = space
        showingEmpty = empty
        activeTab = state.activePage?.tabId
        list.visibility = if (empty) View.GONE else View.VISIBLE
        closeAll.visibility = if (empty) View.GONE else View.VISIBLE
        recentlyClosed.visibility =
            if (state.mode == BrowserController.BrowserMode.REGULAR) View.VISIBLE else View.GONE
        history.visibility = recentlyClosed.visibility
        conversations.visibility = recentlyClosed.visibility
        readLater.visibility = recentlyClosed.visibility
        emptyState.visibility = if (empty && !incognito) View.VISIBLE else View.GONE
        bookmarks.visibility = if (empty || incognito) View.GONE else View.VISIBLE
        downloads.visibility = recentlyClosed.visibility
        settings.visibility = recentlyClosed.visibility
        privateTitle.visibility = if (privateMode) View.VISIBLE else View.GONE
        privateToggle.visibility = if (privateMode || privateModeAvailable) View.VISIBLE else View.GONE
        privateToggle.setImageDrawable(AeriUi.icon(activity, if (privateMode) Icon.EYES_FILLED else Icon.EYES,
            if (privateMode) 24 else 20))
        privateToggle.contentDescription = activity.getString(
            if (privateMode) R.string.aeri_exit_incognito else R.string.aeri_enter_incognito,
        )
        if (firstRender || modeChanged) layoutHeader()
        if (modeChanged) modeMotion.show(incognito, animated = !firstRender)
        if (empty) {
            finishEntry()
            if (becameEmpty || firstRender || modeChanged) {
                revealChrome(includeBars = firstRender || modeChanged, movingBookmark = movingBookmark)
            }
            cards.submitList(emptyList())
            return
        }
        if ((firstRender || modeChanged) && !animateEntry) revealChrome(includeBars = true)
        val activeId = activeTab?.value
        val allTabs = state.overviewTabs
        if (cards.currentList == allTabs) {
            if (spaceChanged) center(activeId)
            return
        }
        val firstLayout = cards.currentList.isEmpty()
        val previousFocus = if (spaceChanged) activeId else pendingFocus ?: focusId() ?: activeId
        val oldPosition = cards.currentList.indexOfFirst { it.value == previousFocus }
        val nextFocus = allTabs.firstOrNull { it.value == previousFocus }
            ?: allTabs.getOrNull(oldPosition.coerceAtMost(allTabs.lastIndex))
        cards.submitList(allTabs) {
            center(nextFocus?.value ?: activeId, verifyAlignment = firstLayout || spaceChanged || pendingFocus != null)
        }
    }

    fun dismiss() {
        releaseCards()
        dialog.dismiss()
    }

    fun releaseCards() {
        if (disposed) return
        disposed = true
        if (snackbarAnchored) host.setSnackbarHost(null, snackbarBottomMargin)
        modeMotion.cancel()
        resetChromeMotion()
        motion.clear()
        hideStrip()
        enterFloatingBar = null
        snap.attachToRecyclerView(null)
        swipe.attachToRecyclerView(null)
        list.adapter = null
    }

    fun focusId(): Int? = snap.findSnapView(layout)?.let(layout::getPosition)
        ?.let(cards.currentList::getOrNull)?.value

    fun refreshThumbnail(tabId: Int) {
        val position = cards.currentList.indexOf(BrowserTabId(tabId))
        if (position >= 0 && !disposed && !transitioning) cards.notifyItemChanged(position)
    }

    private fun restoreSwipedCard(position: Int) {
        swipe.attachToRecyclerView(null)
        swipe.attachToRecyclerView(list)
        cards.notifyItemChanged(position)
    }

    private fun settleFocus() {
        if (focusScheduled || disposed) return
        focusScheduled = true
        val preDraw = object : ViewTreeObserver.OnPreDrawListener {
            private var attempts = 0

            override fun onPreDraw(): Boolean {
                val frame = enterFrame
                val card = pendingFocus?.let { list.findViewHolderForItemId(it.toLong()) } as? Card
                var destination = card?.bounds()
                if (!disposed && pendingFocus != null) {
                    val origin = IntArray(2)
                    list.getLocationOnScreen(origin)
                    val centerX = origin[0] + list.width / 2
                    if (card != null && destination != null && !carouselReady) {
                        val delta = destination.centerX() - centerX
                        if (kotlin.math.abs(delta) > 1) {
                            list.scrollBy(delta, 0)
                            destination = card.bounds()
                        }
                    }
                    if (destination == null || kotlin.math.abs(destination.centerX() - centerX) > 2) {
                        if (attempts++ < 3) {
                            // Wait for the measured card before transferring the page snapshot.
                            center(pendingFocus)
                            return false
                        }
                        destination = null
                    }
                }
                if (list.viewTreeObserver.isAlive) list.viewTreeObserver.removeOnPreDrawListener(this)
                pendingFocus = null
                focusScheduled = false
                if (disposed) return true
                val floatingBar = enterFloatingBar
                if (!animateEntry) {
                    finishEntry()
                    return true
                }
                transitioning = true
                backdrop.alpha = 1f
                showStrip(floatingBar?.let { BarSnapshot.Floating(it) } ?: captureBar(), 0f)
                revealChrome(includeBars = true, morphing = true)
                val drawFrame: (Float) -> Unit = { progress ->
                    body.alpha = progress
                    updateStatusBackdrop(progress)
                    moveStrip(progress)
                    // The browsing bar snapshot slides down first, ahead of the live controls.
                    val dock = ((progress - .65f) / .35f).coerceIn(0f, 1f)
                    controls.alpha = dock
                    controls.translationY = dp(22) * (1f - dock)
                }
                if (frame != null && card != null && destination != null) {
                    card.setPreviewAlpha(0f)
                    motion.animate(frame.bitmap, frame.bounds, destination, opening = true,
                        onFrame = drawFrame, onComplete = {
                            card.setPreviewAlpha(1f)
                            finishEntry()
                        },
                    )
                } else {
                    motion.prepare(drawFrame)
                    motion.settle(1f, 310L, ::finishEntry)
                }
                return true
            }
        }
        list.viewTreeObserver.addOnPreDrawListener(preDraw)
        list.invalidate()
    }

    private fun finishEntry() {
        backExit = null
        if (animateEntry) {
            controls.alpha = 1f
            controls.translationY = 0f
        }
        animateEntry = false
        backdrop.alpha = 1f
        body.alpha = 1f
        updateStatusBackdrop(1f)
        motion.clear()
        hideStrip()
        enterFloatingBar = null
        transitioning = false
        if (!carouselReady && !showingEmpty && !disposed) {
            carouselReady = true
            // RecyclerView may otherwise animate from provisional positions during the morph.
            list.itemAnimator = cardAnimator
            snap.attachToRecyclerView(list)
            activeTab?.let { onCarouselReady(it.value) }
        }
    }

    private fun selectCard(card: Card, id: BrowserTabId) {
        if (transitioning) return
        if (!onSelect(id)) return
        val exit = startExit(id, card)
        if (exit != null) commitExit(exit) else onBack()
    }

    private fun findCard(id: BrowserTabId): Card? =
        list.findViewHolderForItemId(id.value.toLong()) as? Card

    private fun startExit(id: BrowserTabId, card: Card?): Exit? {
        if (!ValueAnimator.areAnimatorsEnabled()) return null
        val bitmap = card?.image() ?: previewFor(id.value)
            ?: enterFrame?.bitmap?.takeIf { id.value == initiallyFocused }
        val origin = card?.bounds() ?: offscreenCardBounds(id)
        val destination = host.liveBounds()
        val bar = captureBar()
        if (bar == null && (bitmap == null || origin == null || destination == null)) {
            return null
        }
        list.stopScroll()
        resetChromeMotion()
        readPageStatusIcons()
        transitioning = true
        showStrip(bar, 1f)
        val drawFrame: (Float) -> Unit = { progress ->
            body.alpha = 1f - progress
            updateStatusBackdrop(1f - progress)
            moveStrip(1f - progress)
        }
        if (bitmap != null && origin != null && destination != null) {
            card?.setPreviewAlpha(0f)
            motion.prepare(bitmap, origin, destination, opening = false, onFrame = drawFrame)
        } else {
            motion.prepare(drawFrame)
        }
        return Exit(id, card)
    }

    private fun offscreenCardBounds(id: BrowserTabId): Rect? {
        val focused = focusId() ?: return null
        val focusedBounds = findCard(BrowserTabId(focused))?.bounds() ?: return null
        val startSide = cards.currentList.indexOf(id) < cards.currentList.indexOf(BrowserTabId(focused))
        val origin = IntArray(2)
        list.getLocationOnScreen(origin)
        val goesLeft = startSide != (list.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        val left = if (goesLeft) origin[0] - cardWidth else origin[0] + list.width
        return Rect(left, focusedBounds.top, left + cardWidth, focusedBounds.bottom)
    }

    private fun commitExit(exit: Exit) {
        motion.settle(1f, 285L) {
            // Let Chromium present the selected tab before handing off the last image.
            host.awaitBrowsingFrame(exit.id.value, Runnable {
                if (!disposed) onBack()
            })
        }
    }

    private fun readPageStatusIcons() {
        pageUsesDarkIcons = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            .isAppearanceLightStatusBars
    }

    private fun updateStatusBackdrop(overviewFraction: Float) {
        backdrop.status.alpha = overviewFraction
        val dark = pageUsesDarkIcons && overviewFraction < .5f
        if (darkStatusIcons == dark) return
        val window = dialog.window ?: return
        WindowCompat.getInsetsController(window, root).isAppearanceLightStatusBars = dark
        darkStatusIcons = dark
    }

    private fun showStrip(bar: BarSnapshot?, hiddenFraction: Float) {
        hideStrip()
        when (bar) {
            is BarSnapshot.Docked -> {
                stripImage.setImageBitmap(bar.bitmap)
                strip.visibility = View.VISIBLE
            }
            is BarSnapshot.Floating -> {
                val origin = IntArray(2)
                floatingStrip.getLocationOnScreen(origin)
                val bounds = bar.frame.bounds
                floatingStripHeight = bounds.height()
                floatingStrip.setImageBitmap(bar.frame.bitmap)
                floatingStrip.imageMatrix = Matrix().apply {
                    setTranslate((bounds.left - origin[0]).toFloat(), (bounds.top - origin[1]).toFloat())
                }
                floatingStrip.visibility = View.VISIBLE
            }
            null -> return
        }
        moveStrip(hiddenFraction)
    }

    private fun moveStrip(hiddenFraction: Float) {
        strip.translationY = stripHeight * hiddenFraction
        floatingStrip.translationY = floatingStripHeight * hiddenFraction
        floatingStrip.alpha = 1f - hiddenFraction
    }

    private fun hideStrip() {
        strip.visibility = View.INVISIBLE
        stripImage.setImageDrawable(null)
        floatingStrip.visibility = View.INVISIBLE
        floatingStrip.setImageDrawable(null)
        floatingStrip.translationY = 0f
    }

    private fun sizeCards(width: Int, height: Int) {
        val oldFocus = pendingFocus ?: focusId()
        previewHeight = (height * 0.67f).toInt()
        cardWidth = minOf((width * 0.64f).toInt(), (height * 0.6f).toInt())
        if (cardWidth <= 0 || previewHeight <= 0) return
        val sidePadding = ((width - cardWidth) / 2 - dp(8)).coerceAtLeast(0)
        val topPadding = ((height - previewHeight - dp(AeriUi.TARGET)) / 2).coerceAtLeast(0)
        list.setPadding(sidePadding, topPadding, sidePadding, 0)
        if (list.isLaidOut) cards.notifyItemRangeChanged(0, cards.itemCount)
        center(oldFocus)
    }

    private fun center(id: Int?, verifyAlignment: Boolean = true) {
        if (cardWidth <= 0 || cards.itemCount == 0) {
            pendingFocus = id
            return
        }
        val index = cards.currentList.indexOfFirst { it.value == id }.coerceAtLeast(0)
        pendingFocus = cards.currentList[index].value.takeIf { verifyAlignment }
        layout.scrollToPositionWithOffset(index, 0)
        if (verifyAlignment) settleFocus()
    }

    private fun secondary(gravity: Int) = FrameLayout.LayoutParams(
        dp(AeriUi.TARGET), dp(AeriUi.TARGET), gravity or Gravity.CENTER_VERTICAL,
    )

    private inner class Cards : ListAdapter<BrowserTabId, Card>(object : DiffUtil.ItemCallback<BrowserTabId>() {
        override fun areItemsTheSame(old: BrowserTabId, new: BrowserTabId) = old == new
        override fun areContentsTheSame(old: BrowserTabId, new: BrowserTabId) = old == new
    }) {
        init { setHasStableIds(true) }

        override fun getItemId(position: Int) = getItem(position).value.toLong()
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Card(LinearLayout(activity))
        override fun onBindViewHolder(holder: Card, position: Int) = holder.bind(getItem(position))
        override fun onViewAttachedToWindow(holder: Card) = holder.observe()
        override fun onViewDetachedFromWindow(holder: Card) = holder.stopObserving()
        override fun onViewRecycled(holder: Card) = holder.clear()
    }

    private inner class Card(private val view: LinearLayout) : RecyclerView.ViewHolder(view) {
        private val favicon = ImageView(activity)
        private val title = AeriUi.text(activity, 15f, AeriUi.MUTED).apply {
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val preview = FrameLayout(activity).apply {
            background = AeriUi.surface(activity, AeriUi.SURFACE, 20)
            clipToOutline = true
        }
        private val screenshot = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val fallback = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        private val fallbackIcon = ImageView(activity)
        private val domain = AeriUi.text(activity, 14f, AeriUi.MUTED).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val close = AeriUi.button(activity, Icon.CLOSE, R.string.aeri_close_tab) {
            bound?.let(onClose)
        }
        private val audio = AeriUi.button(activity, Icon.VOLUME_UP, R.string.aeri_mute_tab) {
            tab?.let { source ->
                val contents = source.webContents ?: return@let
                contents.setAudioMuted(!contents.isAudioMuted)
                showAudio(source)
            }
        }.apply { visibility = View.GONE }
        private var bound: BrowserTabId? = null
        private var tab: Tab? = null
        private var listening = false
        private var imageKey = 0
        private val observer = object : TabObserver {
            override fun onTitleUpdated(tab: Tab) = showMetadata(tab)
            override fun onAlertStateChanged(tab: Tab, alertState: Int) = showAudio(tab)
            override fun onUrlUpdated(tab: Tab) {
                showMetadata(tab)
                loadPreview(tab)
            }
            override fun onFaviconUpdated(tab: Tab, icon: Bitmap?, iconUrl: GURL?) = showMetadata(tab)
        }

        init {
            view.orientation = LinearLayout.VERTICAL
            val header = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, 0, 0)
                addView(favicon, LinearLayout.LayoutParams(dp(21), dp(21)))
                addView(title, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = dp(8) })
                addView(audio, LinearLayout.LayoutParams(dp(AeriUi.TARGET), MATCH_PARENT))
                addView(close, LinearLayout.LayoutParams(dp(AeriUi.TARGET), MATCH_PARENT))
            }
            view.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, dp(AeriUi.TARGET)))
            fallback.addView(fallbackIcon, LinearLayout.LayoutParams(dp(34), dp(34)))
            fallback.addView(domain, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(AeriUi.GAP)
            })
            preview.addView(fallback, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            preview.addView(screenshot, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            preview.setOnClickWithHaptic { bound?.let { selectCard(this, it) } }
            preview.isFocusable = true
            view.addView(preview, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        fun bounds(): Rect? {
            val origin = IntArray(2)
            preview.getLocationOnScreen(origin)
            if (!preview.isShown || preview.width <= 0 || preview.height <= 0) return null
            return Rect(origin[0], origin[1], origin[0] + preview.width, origin[1] + preview.height)
        }

        fun image(): Bitmap? = (screenshot.drawable as? BitmapDrawable)?.bitmap

        fun setPreviewAlpha(alpha: Float) {
            preview.alpha = alpha
        }

        fun bind(id: BrowserTabId) {
            clear()
            view.layoutParams = RecyclerView.LayoutParams(cardWidth, WRAP_CONTENT).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
            preview.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, previewHeight)
            bound = id
            val source = host.findTab(id.value) ?: return
            tab = source
            showMetadata(source)
            loadPreview(source)
            if (view.isAttachedToWindow) observe()
        }

        fun observe() {
            if (listening || tab == null) return
            tab?.addObserver(observer)
            listening = true
            tab?.let(::showAudio)
        }

        fun stopObserving() {
            if (!listening) return
            tab?.removeObserver(observer)
            listening = false
        }

        fun clear() {
            stopObserving()
            bound = null
            tab = null
            imageKey++
            screenshot.setImageDrawable(null)
            preview.alpha = 1f
            title.text = ""
            domain.text = ""
            favicon.setImageDrawable(null)
            fallbackIcon.setImageDrawable(null)
            preview.contentDescription = null
            audio.visibility = View.GONE
        }

        private fun showMetadata(tab: Tab) {
            val hostName = tab.url.host
            val newTab = UrlUtilities.isNtpUrl(tab.url)
            val label = if (newTab) activity.getString(R.string.aeri_new_tab)
                else tab.title.ifBlank { hostName.ifBlank { tab.url.spec } }
            title.text = label
            domain.text = if (newTab) label else hostName.ifBlank { label }
            preview.contentDescription = label
            close.contentDescription = activity.getString(R.string.aeri_close_tab_named, label)
            showAudio(tab)
            val bitmap = if (newTab) null else host.favicon(tab)
            if (bitmap == null) {
                val icon = if (newTab) Icon.PLUS else Icon.GLOBE
                favicon.setImageDrawable(AeriUi.icon(activity, icon))
                fallbackIcon.setImageDrawable(AeriUi.icon(activity, icon, 34))
            } else {
                favicon.setImageBitmap(bitmap)
                fallbackIcon.setImageBitmap(bitmap)
            }
        }

        private fun showAudio(tab: Tab) {
            val contents = tab.webContents
            val muted = contents?.isAudioMuted == true
            val audible = tab.alertState == TabAlert.AUDIO_PLAYING
            val showControl = contents != null && (muted || audible)
            audio.visibility = if (showControl) View.VISIBLE else View.GONE
            if (showControl) {
                audio.setImageDrawable(AeriUi.icon(activity, if (muted) Icon.VOLUME_OFF else Icon.VOLUME_UP))
                audio.contentDescription = activity.getString(
                    if (muted) R.string.aeri_unmute_tab else R.string.aeri_mute_tab,
                    preview.contentDescription?.toString().orEmpty(),
                )
            }
        }

        private fun loadPreview(tab: Tab) {
            val request = ++imageKey
            // A restored tab can still have a disk thumbnail from the stock New Tab page.
            if (tab.isOffTheRecord || UrlUtilities.isNtpUrl(tab.url)) {
                screenshot.setImageDrawable(null)
                return
            }
            val live = previewFor(tab.id)
            screenshot.setImageBitmap(live)
            if (live != null || cardWidth <= 0 || previewHeight <= 0) return
            host.loadThumbnail(tab.id, Size(cardWidth, previewHeight), Callback { bitmap ->
                if (!disposed && request == imageKey) screenshot.setImageBitmap(bitmap)
            })
        }
    }

    private fun dp(value: Int) = AeriUi.dp(activity, value)
}

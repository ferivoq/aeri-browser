// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.chromium.chrome.browser.aeri.AeriUi.Icon
import org.chromium.chrome.browser.aeri.BrowserController.ActivePage
import org.chromium.components.browser_ui.bottomsheet.BottomSheetContent
import org.chromium.components.browser_ui.bottomsheet.BottomSheetController
import org.chromium.components.browser_ui.bottomsheet.BottomSheetType
import org.chromium.components.embedder_support.util.UrlUtilities
import org.chromium.url.GURL

/** The page action sheet uses Chromium's modal sheet, scrim, drag and back handling. */
internal class AeriPageInfo(
    private val context: Context,
    private val sheets: BottomSheetController,
    private val controller: BrowserController,
    initialPage: ActivePage,
    private val host: AeriToolbar.PageActions,
    private val editAddress: () -> Unit,
    private val openBlockingSettings: () -> Unit,
    private val openSiteSettings: () -> Unit,
    private val openTranslate: (() -> Unit)?,
    private val summarize: (() -> Unit)?,
    private val readArticle: (() -> Unit)?,
    private val readingList: AeriReadingList?,
    private val addBookmark: ((AeriBookmarks.Link) -> Unit)?,
    private val openSiteAppearance: (() -> Unit)?,
    private val zapElement: (() -> Unit)?,
    private val readerAppearance: (() -> Unit)?,
    private val exitReader: (() -> Unit)?,
    private val blockingPaused: Boolean,
    private val reloadWithoutBlocking: (() -> Unit)?,
    private val onClosed: (AeriPageInfo) -> Unit,
) : BottomSheetContent {
    private var page = initialPage
    private var lastOptions: AeriToolbar.PageOptions? = null
    private val bookmark = option(Icon.BOOKMARK, R.string.aeri_add_bookmark).apply {
        setOnClickWithHaptic {
            val link = AeriBookmarks.link(page.url, page.title) ?: return@setOnClickWithHaptic
            dismissAnd { addBookmark?.invoke(link) }
        }
    }
    private val body = column().apply {
        setPadding(dp(AeriUi.MARGIN), dp(AeriUi.MARGIN), dp(AeriUi.MARGIN), dp(28))
        background = AeriUi.surface(context, AeriUi.SURFACE, AeriUi.PAGE_INFO_RADIUS, topOnly = true)
    }
    private val scroll = ScrollView(context).apply {
        isFillViewport = false
        isVerticalScrollBarEnabled = false
        addView(body, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val back = AeriUi.button(context, Icon.BACK, R.string.aeri_go_back) {
        if (page.canGoBack) dismissAnd { controller.goBack() }
    }
    private val forward = AeriUi.button(context, Icon.FORWARD, R.string.aeri_go_forward) {
        if (page.canGoForward) dismissAnd { controller.goForward() }
    }
    private val address = AeriUi.text(context, 16f).apply {
        gravity = Gravity.CENTER
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
        background = AeriUi.ripple(context, Color.TRANSPARENT, 24)
        isFocusable = true
        setOnClickWithHaptic { dismissAnd(editAddress) }
    }
    private val copy = AeriUi.button(context, Icon.LINK, R.string.aeri_copy_link) {
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.aeri_copy_link), page.url))
    }
    private val reload = AeriUi.button(context, Icon.RELOAD, R.string.aeri_reload) {
        if (page.isLoading) controller.stopLoading()
        else dismissAnd { controller.reload() }
    }
    private val desktop = CheckBox(context).apply {
        buttonTintList = ColorStateList.valueOf(AeriUi.color(context, AeriUi.MUTED))
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val zoomText = AeriUi.text(context, 13f, AeriUi.MUTED)
    private val zoomOut = AeriUi.button(context, Icon.MINUS, R.string.aeri_zoom_out) {
        host.run(AeriToolbar.Action.ZOOM_OUT)
        render(page)
    }
    private val zoomIn = AeriUi.button(context, Icon.PLUS, R.string.aeri_zoom_in) {
        host.run(AeriToolbar.Action.ZOOM_IN)
        render(page)
    }
    private val desktopRow = option(Icon.DESKTOP, R.string.aeri_desktop_site).apply {
        addView(desktop, LinearLayout.LayoutParams(dp(36), MATCH_PARENT))
        setOnClickWithHaptic { act(AeriToolbar.Action.DESKTOP_SITE) }
    }
    private val translate = option(Icon.GLOBE, R.string.aeri_translate).apply {
        setOnClickWithHaptic { openTranslate?.let(::dismissAnd) }
    }
    private val siteSettings = option(Icon.SETTINGS, R.string.aeri_site_settings).apply {
        setOnClickWithHaptic { dismissAnd(openSiteSettings) }
    }
    private val pin = Shortcut(Icon.PIN_OUTLINE, R.string.aeri_pin) {
        host.togglePin()
        render(page)
    }
    private val find = Shortcut(Icon.FIND, R.string.aeri_find) { act(AeriToolbar.Action.FIND) }
    private val share = Shortcut(Icon.SHARE, R.string.aeri_share) { act(AeriToolbar.Action.SHARE) }

    private val saveTitle = AeriUi.text(context, 15f)
    private val saveForLater = option(Icon.READER, R.string.aeri_save_for_later, saveTitle).apply {
        setOnClickWithHaptic {
            readingList?.save(page.url, page.title)
            renderSaveForLater()
        }
    }

    init {
        val navigation = row().apply {
            background = AeriUi.surface(context, AeriUi.FIELD, 28)
            addView(back, target())
            addView(forward, target())
            addView(address, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(copy, target())
            addView(reload, target())
        }
        body.addView(navigation, vertical(dp(AeriUi.TARGET)))
        val shortcuts = row().apply {
            background = AeriUi.surface(context, AeriUi.GROUP, 16)
            clipToOutline = true
            val actions = listOfNotNull(summarize?.let { action ->
                Shortcut(Icon.LIST, R.string.aeri_summarize) { dismissAnd(action) }
            }, pin, find, share)
            actions.forEachIndexed { index, button ->
                if (index != 0) addView(View(context).apply {
                    setBackgroundColor(AeriUi.color(context, AeriUi.SURFACE))
                },
                    LinearLayout.LayoutParams(dp(1), MATCH_PARENT))
                addView(button, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            }
        }
        body.addView(shortcuts, vertical(dp(78), 20))
        val zoom = row()
        zoom.addView(glyph(Icon.ZOOM), iconSpace())
        zoom.addView(column().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(AeriUi.text(context, 15f).apply { setText(R.string.aeri_zoom) })
            addView(zoomText)
        }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        zoom.addView(zoomOut, target())
        zoom.addView(zoomIn, target())
        val options = column().apply {
            background = AeriUi.surface(context, AeriUi.GROUP, 16)
            clipToOutline = true
            val readerOptions = listOfNotNull(
                readArticle?.let { action ->
                    option(Icon.READER, R.string.aeri_reader_mode).apply {
                        setOnClickWithHaptic { dismissAnd(action) }
                    }
                },
                readerAppearance?.let { action ->
                    option(Icon.READER, R.string.aeri_reader_appearance).apply {
                        setOnClickWithHaptic { dismissAnd(action) }
                    }
                },
                exitReader?.let { action ->
                    option(Icon.CLOSE, R.string.aeri_reader_exit).apply {
                        setOnClickWithHaptic { dismissAnd(action) }
                    }
                },
            )
            val pageActions = listOfNotNull(
                translate, zoom, desktopRow, saveForLater.takeIf { readingList != null },
                bookmark.takeIf { addBookmark != null },
                zapElement?.let { action ->
                    option(Icon.BOLT, R.string.aeri_zap_element).apply {
                        setOnClickWithHaptic { dismissAnd(action) }
                    }
                },
                openSiteAppearance?.let { action ->
                    option(Icon.EYES, R.string.aeri_site_appearance_title).apply {
                        setOnClickWithHaptic { dismissAnd(action) }
                    }
                },
                siteSettings,
            )
            (readerOptions + pageActions).forEachIndexed { index, option ->
                if (index != 0) addView(View(context).apply {
                    setBackgroundColor(AeriUi.color(context, AeriUi.SURFACE))
                },
                    vertical(dp(1)))
                addView(option, vertical(dp(56)))
            }
        }
        body.addView(options, vertical(WRAP_CONTENT, 20))
        renderSaveForLater()
        body.addView(View(context).apply {
            setBackgroundColor(AeriUi.color(context, AeriUi.GROUP))
        }, vertical(dp(1), 16))
        body.addView(option(Icon.SHIELD, R.string.aeri_content_blocking).apply {
            setOnClickWithHaptic { dismissAnd(openBlockingSettings) }
        }, vertical(dp(AeriUi.TARGET), 8))
        if (blockingPaused || reloadWithoutBlocking != null) {
            body.addView(option(Icon.RELOAD, if (blockingPaused) R.string.aeri_restore_blocking
                else R.string.aeri_reload_without_blocking).apply {
                setOnClickWithHaptic {
                    dismiss()
                    if (blockingPaused) controller.reload() else reloadWithoutBlocking?.invoke()
                }
            }, vertical(dp(AeriUi.TARGET)))
        }
        render(initialPage)
    }

    fun render(activePage: ActivePage) {
        if (activePage.tabId != page.tabId) {
            dismiss()
            return
        }
        val previous = page
        val first = lastOptions == null
        page = activePage
        if (page.url != previous.url) renderSaveForLater()
        if (first || page.url != previous.url || page.title != previous.title) {
            val url = GURL(page.url)
            AeriUi.enable(bookmark, UrlUtilities.isHttpOrHttps(url) && url.host.isNotEmpty() &&
                url.username.isEmpty() && url.password.isEmpty())
            val domain = url.host.ifBlank { page.title.ifBlank { page.url } }
            address.text = domain
            address.contentDescription = context.getString(R.string.aeri_edit_address_for, domain)
            AeriUi.enable(copy, page.url.isNotBlank())
        }
        AeriUi.enable(back, page.canGoBack)
        AeriUi.enable(forward, page.canGoForward)
        if (first || page.isLoading != previous.isLoading) {
            reload.contentDescription = context.getString(
                if (page.isLoading) R.string.aeri_stop_loading else R.string.aeri_reload)
            reload.setImageDrawable(AeriUi.icon(context, if (page.isLoading) Icon.STOP else Icon.RELOAD))
        }

        val state = host.read()
        if (state == lastOptions) return
        lastOptions = state
        AeriUi.enable(find, state.canFind)
        AeriUi.enable(share, state.canShare)
        AeriUi.enable(pin, state.canPin)
        pin.setLabel(if (state.pinned) R.string.aeri_unpin else R.string.aeri_pin)
        pin.updateIcon(if (state.pinned) Icon.PIN else Icon.PIN_OUTLINE)
        AeriUi.enable(translate, state.canTranslate && openTranslate != null)
        AeriUi.enable(siteSettings, state.canSetSiteOptions)
        AeriUi.enable(desktopRow, state.canSetSiteOptions)
        desktop.isChecked = state.desktopSite
        desktopRow.contentDescription = context.getString(
            if (state.desktopSite) R.string.aeri_desktop_site_on else R.string.aeri_desktop_site_off,
        )
        val zoomPercent = state.zoomPercent
        zoomText.text = if (zoomPercent != null) context.getString(R.string.aeri_zoom_percent, zoomPercent) else ""
        AeriUi.enable(zoomOut, zoomPercent != null)
        AeriUi.enable(zoomIn, zoomPercent != null)
    }

    fun dismiss(animate: Boolean = true) = sheets.hideContent(this, animate)

    private fun dismissAnd(action: () -> Unit) {
        dismiss(animate = false)
        action()
    }

    private fun act(action: AeriToolbar.Action) = dismissAnd { host.run(action) }

    override fun getContentView(): View = scroll
    override fun getToolbarView(): View? = null
    override fun getVerticalScrollOffset() = scroll.scrollY
    override fun destroy() = onClosed(this)
    @Deprecated("Used by Chromium when BottomSheetTypes is disabled")
    @Suppress("DEPRECATION")
    override fun getPriority() = BottomSheetContent.ContentPriority.HIGH
    override fun getSheetType(): BottomSheetType =
        BottomSheetType.Builder().setUserInitiated(true).setModal(true).build()
    override fun swipeToDismissEnabled() = true
    override fun coversBottomControls() = true
    override fun shouldKeepBrowserControlsVisible() = false
    override fun shouldRepositionSnackbars() = false
    override fun supportsPredictiveBackDismissal() = true
    override fun getOpeningAnimation() = BottomSheetContent.OpeningAnimation(
        AeriUi.SHEET_OPEN_DURATION_MS, AeriUi.sheetOpeningMotion(),
    )
    override fun getSheetBackgroundColorOverride() = AeriUi.color(context, AeriUi.SURFACE)
    override fun getHalfHeightRatio() = BottomSheetContent.HeightMode.DISABLED.toFloat()
    override fun getFullHeightRatio() = BottomSheetContent.HeightMode.WRAP_CONTENT.toFloat()
    override fun getSheetHalfHeightAccessibilityStringId() = R.string.aeri_page_info
    override fun getSheetFullHeightAccessibilityStringId() = R.string.aeri_page_info
    override fun getSheetClosedAccessibilityStringId() = R.string.aeri_page_info_closed

    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }

    private inner class Shortcut(icon: Icon, label: Int, action: () -> Unit) : LinearLayout(context) {
        private val image = glyph(icon)
        private var currentIcon = icon
        private val title = AeriUi.text(context, 12f).apply {
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = AeriUi.ripple(context, Color.TRANSPARENT, 12)
            isFocusable = true
            addView(image, LayoutParams(dp(23), dp(23)))
            addView(title, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
            setLabel(label)
            setOnClickWithHaptic { action() }
        }

        fun setLabel(label: Int) {
            contentDescription = context.getString(label)
            title.setText(label)
        }

        fun updateIcon(icon: Icon) {
            if (currentIcon == icon) return
            currentIcon = icon
            image.setImageDrawable(AeriUi.icon(context, icon))
        }
    }

    private fun renderSaveForLater() {
        val status = readingList?.status(page.url) ?: return
        saveForLater.visibility = if (status == AeriReadingList.Status.UNAVAILABLE) View.GONE else View.VISIBLE
        val label = when (status) {
            AeriReadingList.Status.SAVED -> R.string.aeri_saved_for_later
            AeriReadingList.Status.FULL -> R.string.aeri_read_later_full
            else -> R.string.aeri_save_for_later
        }
        saveTitle.setText(label)
        saveForLater.contentDescription = context.getString(label)
        AeriUi.enable(saveForLater, status == AeriReadingList.Status.AVAILABLE)
    }

    private fun option(icon: Icon, label: Int, title: android.widget.TextView = AeriUi.text(context, 15f)) = row().apply {
        background = AeriUi.ripple(context, Color.TRANSPARENT, 0)
        contentDescription = context.getString(label)
        isFocusable = true
        addView(glyph(icon), iconSpace())
        addView(title.apply {
            setText(label)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun glyph(icon: Icon) = ImageView(context).apply {
        setImageDrawable(AeriUi.icon(context, icon))
        scaleType = ImageView.ScaleType.CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun target() = LinearLayout.LayoutParams(dp(AeriUi.TARGET), MATCH_PARENT)
    private fun iconSpace() = LinearLayout.LayoutParams(dp(AeriUi.TARGET), MATCH_PARENT)
    private fun vertical(height: Int, margin: Int = 0) =
        LinearLayout.LayoutParams(MATCH_PARENT, height).apply { topMargin = dp(margin) }

    private fun dp(value: Int) = AeriUi.dp(context, value)
}

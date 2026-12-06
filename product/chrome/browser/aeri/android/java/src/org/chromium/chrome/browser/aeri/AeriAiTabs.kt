// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.chromium.chrome.browser.tab.Tab
import org.chromium.chrome.browser.tab.TabObserver
import org.chromium.chrome.browser.ui.native_page.BasicNativePage
import org.chromium.chrome.browser.ui.native_page.NativePage
import org.chromium.chrome.browser.ui.native_page.NativePageHost
import org.chromium.components.embedder_support.util.UrlUtilities
import org.chromium.content_public.browser.LoadUrlParams
import org.chromium.ui.base.PageTransition
import org.chromium.url.GURL
import java.util.UUID
import kotlin.math.min

/** Owns live AI tabs. Completed conversations can also be read from local history. */
object AeriAiTabs {
    const val HOST = NativePage.AERI_AI_HOST
    private val byUrl = mutableMapOf<String, Session>()
    private val byTab = mutableMapOf<Int, Session>()

    @JvmStatic
    fun foldBackground(context: android.content.Context) = AeriUi.aiSurfaceTop(context, summary = true)

    @JvmStatic
    fun foldNavigationBarColor(context: android.content.Context) =
        AeriUi.color(context, AeriUi.PRIVATE_SURFACE)

    internal data class Result(
        val status: Int,
        val text: String = "",
        val sources: List<AeriResearch.Source> = emptyList(),
        val finished: Boolean = false,
        val failed: Boolean = false,
        val external: Boolean = false,
        val review: String? = null,
        val canAsk: Boolean = false,
        val history: List<Pair<String, String>> = emptyList(),
        val pendingQuestion: String? = null,
        val followUpText: String = "",
        val diagnostic: String? = null,
    )

    internal data class SummarySource(val tabId: Int, val url: GURL)

    internal data class SummaryExit(
        val source: SummarySource,
        val bitmap: Bitmap,
        val card: RectF?,
        val outgoing: AeriPageCapture.Frame?,
    )

    internal class Session(
        val query: String?,
        val article: String?,
        folded: AeriFoldPreview.Preview?,
        val source: SummarySource? = null,
        externalContext: Context? = null,
    ) {
        private val id = UUID.randomUUID().toString()
        var archiveId = id
            private set
        val resumed get() = archiveId != id
        var revealComposer = false
        val url = "chrome-native://$HOST/$id"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val result = MutableStateFlow(Result(
            if (query == null) R.string.aeri_ai_reading else R.string.aeri_ai_researching,
            external = externalContext != null,
        ))
        val chat = externalContext?.let { AeriChatConversation(it.applicationContext, query == null, scope, result) }
        private var history: AeriAiHistory.Recorder? = null
        val updates = result.asStateFlow()
        private val firstFrame = CompletableDeferred<Boolean>()
        var owner: Int? = null
        var scrollY = 0
        var followAnswer = true
        var webUrl: String? = null
        private var entrance = folded
        private val thumbnail = folded?.bitmap?.let {
            val width = min(it.width, 600)
            it.scale(width, (it.height * width / it.width).coerceAtLeast(1))
        }

        fun preview(): AeriFoldPreview.Preview? {
            val first = entrance
            entrance = null
            return first ?: thumbnail?.let { AeriFoldPreview.Preview(it) }
        }

        fun markPresented() {
            firstFrame.complete(true)
        }

        suspend fun awaitPresentation() = firstFrame.await()

        fun resume(talk: AeriAiHistory.Talk): Boolean {
            if (chat?.resume(talk) != true) return false
            archiveId = talk.item.id
            revealComposer = true
            return true
        }

        fun attachHistory(tab: Tab) {
            if (tab.isOffTheRecord) return
            val title = query ?: article?.takeIf(String::isNotBlank) ?: source?.url?.host?.takeIf(String::isNotBlank)
                ?: tab.context.getString(R.string.aeri_page_summary)
            val recorder = AeriAiHistory.Recorder(tab.context, archiveId, title, query == null)
            history = recorder
            chat?.onCompleted = recorder::completed
        }

        fun start(evidence: AeriAi.Evidence?) {
            scope.launch {
                try {
                    if (chat != null && !chat.enabled()) {
                        fail(R.string.aeri_chat_disabled)
                        return@launch
                    }
                    if (chat != null && query != null && query.length > AeriChatContext.MAX_QUESTION) {
                        fail(R.string.aeri_chat_long_question)
                        return@launch
                    }
                    val sources = if (query == null) {
                        listOf(evidence ?: throw AeriAi.Failure(R.string.aeri_ai_no_page_text))
                    } else {
                        val found = AeriResearch.find(query)
                        if (found.isEmpty()) throw AeriAi.Failure(R.string.aeri_ai_no_sources)
                        result.update { it.copy(sources = found) }
                        found.map { AeriAi.Evidence(it.title, it.excerpt) }
                    }
                    if (chat != null) {
                        val payload = if (query == null) {
                            source?.let { AeriChatContext.summary(it.url.spec, sources.single()) }
                        } else AeriChatContext.research(query, result.value.sources)
                        if (payload == null) fail(R.string.aeri_chat_no_shareable_content)
                        else chat.prepare(payload)
                        return@launch
                    }
                    val outcome = AeriAi.write(query, sources,
                        { status -> result.update { it.copy(status = status) } },
                        { text -> result.update { it.copy(text = text) } },
                    )
                    result.update { it.copy(finished = true, status = outcome) }
                    if (outcome == R.string.aeri_ai_complete) history?.completed(result.value, false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: AeriAi.Failure) {
                    fail(failure.label)
                } catch (_: Exception) {
                    fail(if (chat != null) R.string.aeri_chat_request_failed else R.string.aeri_ai_failed)
                }
            }
        }

        private fun fail(status: Int) {
            result.update { it.copy(status = status, finished = true, failed = true) }
        }

        fun destroy() {
            entrance = null
            firstFrame.complete(false)
            scope.cancel()
        }
    }

    internal fun open(session: Session, openTab: (String) -> Tab?): Tab? {
        byUrl[session.url] = session
        val tab = openTab(session.url)
        if (tab != null) {
            session.attachHistory(tab)
            return tab
        }
        byUrl.remove(session.url)
        session.destroy()
        return null
    }

    internal fun forTab(tab: Tab) = byTab[tab.id]

    internal fun panelFor(tab: Tab?) = (tab?.nativePage as? AeriAiPage)?.panel

    internal fun tabsForConversation(id: String) = byTab.filterValues { it.archiveId == id }.keys

    internal fun refreshChatAccess() {
        byUrl.values.forEach { it.chat?.checkAccess() }
    }

    internal fun bindPageActions(tab: Tab?, onSummaryBack: ((SummaryExit) -> Unit)?, onConversations: (() -> Unit)?) {
        if (tab == null) return
        val page = tab.nativePage as? AeriAiPage ?: return
        page.onSummaryBack = onSummaryBack
        page.panel.openConversations = if (tab.isOffTheRecord) null else onConversations
    }

    @JvmStatic
    fun summaryReturnTabId(tab: Tab): Int =
        (tab.nativePage as? AeriAiPage)?.source?.tabId ?: Tab.INVALID_TAB_ID

    @JvmStatic
    fun createPage(host: NativePageHost, tab: Tab, url: String): NativePage {
        val session = byUrl[url]?.takeIf { !tab.isOffTheRecord && (it.owner == null || it.owner == tab.id) }
        if (session != null && session.owner == null) {
            session.owner = tab.id
            byTab[tab.id] = session
            tab.addObserver(object : TabObserver {
                override fun onDestroyed(tab: Tab) {
                    byUrl.remove(session.url)
                    byTab.remove(tab.id, session)
                    session.destroy()
                }
            })
        }
        return AeriAiPage(host, session).apply { updateForUrl(url) }
    }

    @JvmStatic
    fun capture(page: NativePage?, result: AeriPageCapture.Result): Boolean {
        if (page !is AeriAiPage) return false
        result.onCaptured(captureView(page.view))
        return true
    }

    internal fun captureView(view: View): AeriPageCapture.Frame? {
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
        val bounds = Rect()
        if (!view.getGlobalVisibleRect(bounds) || bounds.isEmpty) return null
        val scale = min(1f, 768f / view.width)
        val bitmap = createBitmap((view.width * scale).toInt().coerceAtLeast(1),
            (view.height * scale).toInt().coerceAtLeast(1))
        view.draw(Canvas(bitmap).apply { scale(scale, scale) })
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        bounds.set(location[0], location[1], location[0] + view.width, location[1] + view.height)
        return AeriPageCapture.Frame(bitmap, bounds)
    }

    private class AeriAiPage(
        host: NativePageHost,
        private val session: AeriAiTabs.Session?,
    ) : BasicNativePage(host) {
        private val context = host.context
        val source get() = session?.source
        var onSummaryBack: ((SummaryExit) -> Unit)? = null
        val panel = AeriAiPanel(context, session) { address ->
            val url = GURL(address)
            if (UrlUtilities.isHttpOrHttps(url)) {
                host.openNewTab(LoadUrlParams(url.spec, PageTransition.LINK))
            }
        }

        init {
            initWithView(panel.view)
        }

        override fun getHost() = AeriAiTabs.HOST
        override fun getTitle() = session?.query ?: context.getString(R.string.aeri_page_summary)
        override fun getBackgroundColor() = panel.backgroundColor
        override fun needsToolbarShadow() = false
        override fun supportsEdgeToEdgeOnBottom() = true
        override fun notifyHidingWithBack() {
            val action = onSummaryBack ?: return
            val returnPage = source ?: return
            panel.summaryExit(returnPage)?.let(action)
        }

        override fun destroy() {
            onSummaryBack = null
            panel.openConversations = null
            panel.destroy()
            super.destroy()
        }
    }
}

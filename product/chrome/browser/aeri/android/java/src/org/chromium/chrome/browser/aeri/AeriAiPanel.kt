// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.URI

/** Native content for a browser tab. Model output is rendered as text. */
internal class AeriAiPanel(
    private val context: Context,
    private val session: AeriAiTabs.Session?,
    private val openSource: (String) -> Unit,
) {
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val page = session?.preview()
    private val query = session?.query
    private val motion = PathInterpolator(0.2f, 0f, 0f, 1f)
    val view = FrameLayout(context)
    private val stack = column()
    private val location = IntArray(2)
    private val displayFrame = Rect()
    private var browserBarTop: Int? = null
    val followUpDock: View?
    private val base = AeriUi.color(context, AeriUi.PRIVATE_SURFACE)
    val backgroundColor = AeriUi.aiSurfaceTop(context, summary = query == null)
    private val content = column().apply {
        clipChildren = false
        clipToPadding = false
        setPaddingRelative(dp(20), dp(10), dp(20), dp(if (query == null) 28 else 70))
    }
    private val scroll = ReplyScrollView(context, content, session?.followAnswer ?: true) {
        session?.followAnswer = it
    }
    private var followGeneration = session?.updates?.value?.finished == false
    private val preview = page?.let { AeriFoldPreview(context, it.bitmap) }
    private val status = AeriUi.text(context, 14f, AeriUi.MUTED).apply {
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val generationState = AeriUi.text(context, 13f, AeriUi.MUTED).apply {
        gravity = Gravity.CENTER
        setPaddingRelative(dp(20), dp(4), dp(20), dp(5))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    private val spinner = ProgressBar(context).apply {
        indeterminateTintList = ColorStateList.valueOf(AeriUi.accent(context))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val loading = column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, dp(20), 0, dp(22))
        addView(status)
        addView(spinner, LinearLayout.LayoutParams(dp(24), dp(24)).apply { topMargin = dp(14) })
    }
    private val intro = answerText()
    private val answer = answerText()

    private fun answerText() = AeriStreamingText(context).apply {
        setTextIsSelectable(true)
        if (query != null) movementMethod = LinkMovementMethod.getInstance()
        setLineSpacing(dp(4).toFloat(), 1.08f)
        setPadding(0, dp(10), 0, dp(18))
        visibility = View.GONE
    }
    private val sources = column()
    private var floating: ObjectAnimator? = null
    private var resizing: ValueAnimator? = null
    private var entered = false
    private var failed = false
    private var pendingAnswer = ""
    private var animationReady = page?.origin == null || !ValueAnimator.areAnimatorsEnabled()
    private var complete = false
    private var statusLabel = 0
    private var diagnostic: String? = null
    private var lastLead = ""
    private var lastBody = ""
    private val reveal = Runnable {
        animationReady = true
        updateAnswer()
    }
    private var sourceLinks = emptyList<AeriResearch.Source>()

    private val conversations = AeriUi.conversationsButton(context) { openConversations?.invoke() }.apply {
        visibility = View.GONE
    }
    var openConversations: (() -> Unit)? = null
        set(value) {
            field = value
            conversations.visibility = if (value == null) View.GONE else View.VISIBLE
        }

    init {
        view.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(backgroundColor, base))
        if (query == null) {
            val header = FrameLayout(context).apply { minimumHeight = dp(AeriUi.TARGET) }
            header.addView(AeriUi.text(context, 16f).apply {
                setText(R.string.aeri_page_summary)
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                ViewCompat.setAccessibilityHeading(this, true)
            }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER).apply {
                marginStart = dp(AeriUi.TARGET + 8)
                marginEnd = dp(AeriUi.TARGET + 8)
            })
            header.addView(conversations, FrameLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET),
                Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(8) })
            stack.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        } else {
            val queryBar = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(AeriUi.TARGET + 8)
                background = AeriUi.surface(context, AeriUi.GROUP, 22)
                setPaddingRelative(dp(15), dp(4), dp(4), dp(4))
            }
            queryBar.addView(ImageView(context).apply {
                setImageDrawable(AeriUi.icon(context, AeriUi.Icon.SEARCH, 18))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(8) })
            queryBar.addView(AeriUi.text(context, 16f).apply {
                text = AeriAi.displayText(query)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                ViewCompat.setAccessibilityHeading(this, true)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            queryBar.addView(conversations, LinearLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET)))
            stack.addView(queryBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(10)
                bottomMargin = dp(4)
                marginStart = dp(20)
                marginEnd = dp(20)
            })
        }
        preview?.let { image ->
            content.addView(image, LinearLayout.LayoutParams(MATCH_PARENT, dp(184)).apply {
                topMargin = dp(6)
            })
        }
        session?.article?.takeIf(String::isNotBlank)?.let { title ->
            if (preview != null || session.resumed) {
                content.addView(AeriUi.text(context, 12f, AeriUi.MUTED).apply {
                    text = AeriAi.displayText(title)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(5), 0, 0)
                })
            }
        }
        content.addView(loading, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(intro, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(sources, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(answer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val chatControls = session?.chat?.let { chat ->
            AeriChatControls(context, chat::send, chat::ask, chat::cancelReview, ::formatAnswer,
                if (session.query != null) chat::searchMore else null).also {
                content.addView(it.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        }
        followUpDock = chatControls?.dock
        stack.addView(generationState, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        stack.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        followUpDock?.let { dock ->
            stack.addView(dock, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateBottomInset() }
            ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
                updateBottomInset(insets)
                insets
            }
            ViewCompat.setWindowInsetsAnimationCallback(view, object :
                WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: List<WindowInsetsAnimationCompat>,
                ): WindowInsetsCompat {
                    updateBottomInset(insets)
                    return insets
                }
            })
        }
        view.addView(stack, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        view.doOnPreDraw {
            enterPreview()
            scroll.scrollTo(0, session?.scrollY ?: 0)
            if (session?.revealComposer == true) {
                session.revealComposer = false
                scroll.post { if (view.isAttachedToWindow) scroll.scrollTo(0, content.height) }
            }
            scroll.setOnScrollChangeListener { _, _, y, _, _ -> session?.scrollY = y }
            view.postOnAnimation {
                if (view.isAttachedToWindow && view.isShown) session?.markPresented()
            }
        }
        if (session == null) {
            complete = true
            statusLabel = R.string.aeri_ai_expired
            updateStatus()
        } else {
            scope.launch {
                var previous = session.updates.value
                var firstUpdate = true
                session.updates.collect { result ->
                    val startingReply = !result.finished && result.review == null && result.pendingQuestion != null &&
                        (previous.finished || previous.review != null || result.pendingQuestion != previous.pendingQuestion)
                    if (result.failed || result.review != null) {
                        followGeneration = false
                        scroll.clearReply()
                    } else if (!result.finished) {
                        followGeneration = true
                        if (startingReply) scroll.beginReply()
                    }
                    if (result.sources != sourceLinks) showSources(result.sources)
                    chatControls?.update(result)
                    // The pinned composer can be used while reading anywhere in a long answer.
                    // Bring its review into the viewport once, leaving the full disclosure scrollable.
                    if (result.pendingQuestion != null && result.review != null && previous.review == null &&
                        chatControls != null) {
                        scroll.doOnPreDraw {
                            if (chatControls.reviewView.isShown) {
                                val rect = Rect()
                                chatControls.reviewView.getDrawingRect(rect)
                                content.offsetDescendantRectToMyCoords(chatControls.reviewView, rect)
                                scroll.scrollTo(0, rect.top - dp(8))
                            }
                        }
                    }
                    pendingAnswer = result.text
                    diagnostic = result.diagnostic.takeIf { result.failed }
                    complete = result.finished
                    failed = result.failed
                    statusLabel = if (!result.external && result.failed && result.text.isNotBlank()) {
                        R.string.aeri_ai_interrupted
                    } else result.status
                    if (complete) floating?.cancel()
                    updateAnswer()
                    updateStatus()
                    if (followGeneration && (firstUpdate || startingReply || result.followUpText != previous.followUpText ||
                            result.history != previous.history)) {
                        chatControls?.latestAnswerView()?.let(scroll::follow)
                    }
                    if (result.finished) scroll.finishReply()
                    previous = result
                    firstUpdate = false
                }
            }
        }
    }

    fun setBrowserBarTop(screenY: Int?) {
        if (browserBarTop == screenY) return
        browserBarTop = screenY
        updateBottomInset()
    }

    private fun updateBottomInset(insets: WindowInsetsCompat? = ViewCompat.getRootWindowInsets(view)) {
        if (followUpDock == null || !view.isLaidOut || insets == null) return
        // BasicNativePage may already reserve space for the classic toolbar or for the IME.
        // Subtract only their intersection with this particular panel's on-screen bounds.
        view.getLocationOnScreen(location)
        val panelBottom = location[1] + view.height
        val safe = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        val keyboardOpen = ime.bottom > safe.bottom
        val usableBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val window = context.getSystemService(WindowManager::class.java)?.currentWindowMetrics?.bounds
            (window?.bottom ?: panelBottom) - maxOf(safe.bottom, ime.bottom)
        } else {
            view.getWindowVisibleDisplayFrame(displayFrame)
            displayFrame.bottom
        }
        val edge = if (keyboardOpen) usableBottom else minOf(usableBottom, browserBarTop ?: panelBottom)
        val overlap = (panelBottom - edge).coerceIn(0, view.height)
        if (stack.paddingBottom != overlap) stack.setPadding(0, 0, 0, overlap)
    }

    fun destroy() {
        scope.cancel()
        scroll.clearReply()
        view.removeCallbacks(reveal)
        floating?.cancel()
        resizing?.cancel()
        preview?.animate()?.cancel()
        page?.presented?.invoke()
    }

    fun summaryExit(source: AeriAiTabs.SummarySource): AeriAiTabs.SummaryExit? {
        if (!ValueAnimator.areAnimatorsEnabled()) return null
        val image = preview ?: return null
        val bitmap = page?.bitmap ?: return null
        val card = image.visibleCardOnScreen()
        val alpha = image.alpha
        val outgoing = try {
            image.alpha = 0f
            AeriAiTabs.captureView(view)
        } finally {
            image.alpha = alpha
        }
        return AeriAiTabs.SummaryExit(source, bitmap, card, outgoing)
    }

    private fun enterPreview() {
        val image = preview ?: return
        val origin = page?.origin
        val target = image.cardOnScreen()
        if (origin != null && target.width() > 0 && ValueAnimator.areAnimatorsEnabled()) {
            image.scaleX = origin.width() / target.width()
            image.scaleY = origin.height() / target.height()
            image.translationX = origin.centerX() - target.centerX()
            image.translationY = origin.centerY() - target.centerY()
            loading.alpha = 0f
            loading.animate().alpha(1f).setStartDelay(105L).setDuration(190L).start()
            image.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(380L).setInterpolator(motion).withEndAction {
                    floatPreview()
                    view.postDelayed(reveal, 625L)
                }.start()
        } else {
            animationReady = true
            floatPreview()
            updateAnswer()
        }
        page?.presented?.invoke()
    }

    private fun floatPreview() {
        val image = preview ?: return
        if (entered || complete || failed || !ValueAnimator.areAnimatorsEnabled()) return
        floating = ObjectAnimator.ofFloat(image, View.TRANSLATION_Y, 0f, -dp(9).toFloat()).apply {
            duration = 1040L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun showSources(results: List<AeriResearch.Source>) {
        sourceLinks = results
        sources.removeAllViews()
        if (results.isEmpty()) return
        sources.addView(AeriUi.text(context, 13f, AeriUi.MUTED).apply {
            setText(R.string.aeri_ai_sources)
            setTypeface(typeface, Typeface.BOLD)
            setPaddingRelative(0, dp(9), 0, dp(9))
            ViewCompat.setAccessibilityHeading(this, true)
        })
        val row = LinearLayout(context)
        results.filter { it.url.isNotBlank() }.forEach { source ->
            val site = runCatching { URI(source.url).host.removePrefix("www.") }.getOrDefault("")
            val card = column().apply {
                minimumHeight = dp(112)
                background = AeriUi.ripple(context, AeriUi.GROUP, 16)
                setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
                isFocusable = true
                setOnClickWithHaptic { openSource(source.url) }
            }
            card.addView(AeriUi.text(context, 14f).apply {
                text = AeriAi.displayText(source.title)
                gravity = Gravity.TOP
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(typeface, Typeface.BOLD)
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            val provenance = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            val favicon = ImageView(context).apply {
                setImageDrawable(AeriUi.icon(context, AeriUi.Icon.GLOBE, 18))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            provenance.addView(favicon, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) })
            // Opening an archived conversation only reads local data. Newly researched sources
            // carry excerpts and can use the normal favicon loader.
            if (session?.resumed != true || source.excerpt.isNotBlank()) {
                scope.launch { AeriResearch.favicon(source)?.let(favicon::setImageBitmap) }
            }
            provenance.addView(AeriUi.text(context, 11f, AeriUi.MUTED).apply {
                text = site
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            card.addView(provenance)
            row.addView(card, LinearLayout.LayoutParams(dp(152), dp(112)).apply { marginEnd = dp(8) })
        }
        sources.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            setPadding(0, 0, 0, dp(12))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun updateStatus() {
        if (statusLabel == 0) return
        val target = if (entered) generationState else status
        val message = diagnostic?.let { code ->
            context.getString(statusLabel) + "\n" + context.getString(R.string.aeri_chat_connection_details, code)
        } ?: context.getText(statusLabel)
        if (!TextUtils.equals(target.text, message)) target.text = message
        loading.visibility = if (entered) View.GONE else View.VISIBLE
        generationState.visibility = if (entered) View.VISIBLE else View.GONE
        spinner.visibility = if (complete) View.GONE else View.VISIBLE
    }

    private fun updateAnswer() {
        if (pendingAnswer.isBlank()) {
            // AICore can reject a response after some of its text has streamed.
            if (entered) {
                entered = false
                lastLead = ""
                lastBody = ""
                intro.display("", animate = false)
                answer.display("", animate = false)
                intro.visibility = View.GONE
                answer.visibility = View.GONE
            }
            return
        }
        if (!animationReady || !complete && pendingAnswer.length < 52) return
        val stableEnd = if (complete) pendingAnswer.length else pendingAnswer.indexOfLast(Char::isWhitespace) + 1
        val clean = AeriAi.displayText(pendingAnswer.take(stableEnd)).trimEnd()
        if (clean.isEmpty()) return
        val nextSection = if (query == null) -1 else clean.indexOf("\n##")
        val lead = if (nextSection >= 0) clean.substring(0, nextSection).trimEnd() else clean
        val body = if (nextSection >= 0) clean.substring(nextSection + 1) else ""
        val textChanged = lead != lastLead || body != lastBody
        if (lead != lastLead) {
            lastLead = lead
            intro.display(formatAnswer(lead), animate = entered)
        }
        if (body != lastBody) {
            lastBody = body
            answer.visibility = if (body.isNotEmpty()) View.VISIBLE else View.GONE
            answer.display(formatAnswer(body), animate = entered)
        }
        if (textChanged && followGeneration) {
            scroll.follow(if (body.isEmpty()) intro else answer)
            if (complete) scroll.finishReply()
        }
        if (entered) return
        entered = true
        floating?.cancel()
        intro.visibility = View.VISIBLE
        updateStatus()
        val image = preview
        val readyHeight = dp(216)
        if (image != null) {
            if (image.isLaidOut && ValueAnimator.areAnimatorsEnabled()) {
                image.animate().translationY(0f).setDuration(270L).start()
                resizing = ValueAnimator.ofInt(image.height, readyHeight).apply {
                    duration = 285L
                    interpolator = motion
                    addUpdateListener { animation ->
                        image.layoutParams = image.layoutParams.apply { height = animation.animatedValue as Int }
                    }
                    start()
                }
            } else image.layoutParams = image.layoutParams.apply { height = readyHeight }
        }
        if (ValueAnimator.areAnimatorsEnabled() && view.isLaidOut) {
            intro.alpha = 0f
            intro.translationY = dp(10).toFloat()
            intro.animate().alpha(1f).translationY(0f).setDuration(260L).setInterpolator(motion).start()
        }
    }

    private fun formatAnswer(text: String) = AeriAnswerFormat.render(context, text, sourceLinks, openSource)

    private fun dp(size: Int) = AeriUi.dp(context, size)
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
}

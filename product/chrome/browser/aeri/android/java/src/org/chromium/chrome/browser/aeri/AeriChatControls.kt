// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Native conversation controls with a pinned composer and optional request review. */
internal class AeriChatControls(
    private val context: Context,
    private val send: () -> Unit,
    private val ask: (String) -> Unit,
    private val cancelReview: () -> Unit,
    private val formatAnswer: (String) -> CharSequence,
    private val searchMore: ((String) -> Unit)? = null,
) {
    val view = column().apply {
        visibility = View.GONE
        isFocusableInTouchMode = true
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }
    private var review: String? = null
    private var history: List<Pair<String, String>> = emptyList()
    private var pendingQuestion: String? = null
    private var lastFollowUpText = ""
    private val preferences = AeriPreferences(context)
    private val submitLabel: Int
        get() = if (preferences.reviewChatRequests) R.string.aeri_chat_review_question
            else R.string.aeri_chat_send_question

    private val transcript = column()
    private val currentQuestion = question()
    private val currentAnswer = AeriStreamingText(context).apply {
        setTextIsSelectable(true)
        movementMethod = LinkMovementMethod.getInstance()
        setLineSpacing(dp(2).toFloat(), 1.04f)
        visibility = View.GONE
    }
    private val waitingStatus = AeriUi.text(context, 14f, AeriUi.MUTED).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val waiting = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(0, dp(12), 0, dp(12))
        visibility = View.GONE
        addView(ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(AeriUi.accent(context))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })
        addView(waitingStatus, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }
    private val reviewPanel = column().apply {
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = AeriUi.surface(context, AeriUi.GROUP, 22)
    }
    private val preview = AeriUi.text(context, 14f).apply {
        setTextIsSelectable(true)
        setLineSpacing(dp(2).toFloat(), 1f)
        visibility = View.GONE
    }
    private val disclosure = action(R.string.aeri_chat_show_request, primary = false) { togglePreview() }
    private val confirm = action(R.string.aeri_chat_send, primary = true) {
        if (review != null) {
            draft.text.clear()
            send()
        }
    }
    private val edit = action(R.string.aeri_chat_edit_question, primary = false) {
        pendingQuestion?.let {
            draft.setText(it)
            draft.setSelection(draft.length())
            cancelReview()
        }
    }
    private val draft = AeriUi.librarySearchField(context, R.string.aeri_chat_ask).apply {
        filters = arrayOf(InputFilter.LengthFilter(AeriChatContext.MAX_QUESTION))
        imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setImeActionLabel(context.getString(submitLabel), EditorInfo.IME_ACTION_GO)
        setPaddingRelative(dp(14), 0, dp(2), 0)
        setOnEditorActionListener { _, action, event ->
            val submit = action == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (submit) prepareQuestion(ask)
            submit
        }
    }
    private val prepare = AeriUi.button(context, AeriUi.Icon.FORWARD, submitLabel,
        AeriUi.PILL) { prepareQuestion(ask) }
    private val moreSources = action(R.string.aeri_chat_search_more_short, primary = false) {
        searchMore?.let(::prepareQuestion)
    }.apply {
        contentDescription = context.getString(R.string.aeri_chat_more_sources)
        setSingleLine()
        setPaddingRelative(dp(8), dp(4), dp(8), dp(4))
    }
    private val moreDetail = AeriUi.text(context, 13f, AeriUi.MUTED).apply {
        setText(R.string.aeri_chat_more_sources_detail)
        visibility = View.GONE
    }
    val dock = column().apply {
        visibility = View.GONE
        isFocusableInTouchMode = true
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        setPaddingRelative(dp(16), dp(6), dp(16), dp(8))
        if (searchMore != null) addView(moreDetail, wide().apply { bottomMargin = dp(4) })
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = AeriUi.surface(context, AeriUi.GROUP, 28)
            setPaddingRelative(0, dp(3), dp(3), dp(3))
            addView(draft, LinearLayout.LayoutParams(0, dp(AeriUi.TARGET), 1f))
            if (searchMore != null) addView(moreSources, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(prepare, LinearLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET)))
        }, wide())
    }
    val reviewView: View get() = reviewPanel

    init {
        view.addView(transcript, wide())
        view.addView(currentQuestion, bubbleParams())
        view.addView(waiting, wide())
        view.addView(currentAnswer, wide())
        view.addView(reviewPanel, wide(12))
        reviewPanel.addView(AeriUi.text(context, 17f).apply {
            setText(R.string.aeri_chat_review_heading)
            setTypeface(typeface, Typeface.BOLD)
            ViewCompat.setAccessibilityHeading(this, true)
        })
        reviewPanel.addView(AeriUi.text(context, 14f, AeriUi.MUTED).apply {
            setText(R.string.aeri_chat_review_detail)
        }, wide(4))
        reviewPanel.addView(disclosure, wide(6))
        reviewPanel.addView(preview, wide(6))
        reviewPanel.addView(confirm, wide(8))
        reviewPanel.addView(edit, wide(2))
        draft.setOnFocusChangeListener { _, focused ->
            prepare.contentDescription = context.getString(submitLabel)
            draft.setImeActionLabel(context.getString(submitLabel), EditorInfo.IME_ACTION_GO)
            showSearchDisclosure(focused && draft.length() > 0)
        }
        draft.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val enabled = !s.isNullOrBlank()
                prepare.isEnabled = enabled
                prepare.alpha = if (enabled) 1f else 0.45f
                moreSources.isEnabled = enabled
                moreSources.alpha = prepare.alpha
                showSearchDisclosure(enabled && draft.hasFocus())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        prepare.isEnabled = false
        prepare.alpha = 0.45f
        moreSources.isEnabled = false
        moreSources.alpha = prepare.alpha
    }

    fun update(state: AeriAiTabs.Result) {
        view.visibility = if (state.external) View.VISIBLE else View.GONE
        dock.visibility = if (state.external && state.canAsk && state.review == null) View.VISIBLE else View.GONE
        if (!state.external) return
        prepare.contentDescription = context.getString(submitLabel)
        draft.setImeActionLabel(context.getString(submitLabel), EditorInfo.IME_ACTION_GO)
        if (state.history != history) {
            history = state.history
            transcript.removeAllViews()
            for ((prompt, response) in history) {
                transcript.addView(question().apply { text = AeriAi.displayText(prompt) }, bubbleParams())
                transcript.addView(AeriUi.text(context, 16f).apply {
                    setTextIsSelectable(true)
                    movementMethod = LinkMovementMethod.getInstance()
                    text = formatAnswer(AeriAi.displayText(response))
                    setLineSpacing(dp(2).toFloat(), 1.04f)
                }, wide())
            }
        }
        if (review != state.review) {
            review = state.review
            preview.text = null
            preview.visibility = View.GONE
            disclosure.setText(R.string.aeri_chat_show_request)
        }
        pendingQuestion = state.pendingQuestion
        val showCurrent = pendingQuestion != null && review == null
        currentQuestion.visibility = if (showCurrent) View.VISIBLE else View.GONE
        if (showCurrent && currentQuestion.text != pendingQuestion) {
            currentQuestion.text = AeriAi.displayText(pendingQuestion.orEmpty())
        }
        waiting.visibility = if (showCurrent && !state.finished && state.followUpText.isEmpty()) View.VISIBLE else View.GONE
        if (waiting.isVisible) waitingStatus.setText(state.status)
        currentAnswer.visibility = if (showCurrent && state.followUpText.isNotEmpty()) View.VISIBLE else View.GONE
        if (lastFollowUpText != state.followUpText) {
            lastFollowUpText = state.followUpText
            currentAnswer.display(formatAnswer(AeriAi.displayText(lastFollowUpText)), animate = showCurrent)
        }
        edit.visibility = if (pendingQuestion != null) View.VISIBLE else View.GONE
        reviewPanel.visibility = if (review != null) View.VISIBLE else View.GONE
    }

    fun latestAnswerView(): View? = when {
        currentAnswer.isVisible -> currentAnswer
        waiting.isVisible -> waiting
        currentQuestion.isVisible -> currentQuestion
        else -> transcript.getChildAt(transcript.childCount - 1)
    }

    private fun togglePreview() {
        val raw = review ?: return
        val expand = preview.visibility != View.VISIBLE
        if (expand && preview.text.isEmpty()) preview.text = readable(raw)
        preview.visibility = if (expand) View.VISIBLE else View.GONE
        disclosure.setText(if (expand) R.string.aeri_chat_hide_request else R.string.aeri_chat_show_request)
    }

    private fun readable(raw: String): String {
        fun evidence(value: JSONObject): String = buildString {
            val label = when (value.getString("task")) {
                "summary" -> R.string.aeri_page_summary
                "research" -> R.string.aeri_search_for_me
                else -> {
                    append(value.toString(2))
                    return@buildString
                }
            }
            if (value.optString("basis") == "saved_conversation") {
                appendLine(context.getString(R.string.aeri_chat_saved_context))
                appendLine(context.getString(R.string.aeri_chat_saved_basis))
            }
            append(context.getString(label))
            if (value.has("title")) appendLine().append(value.getString("title"))
            if (value.has("question")) appendLine().append(value.getString("question"))
            val sources = value.getJSONArray("sources")
            for (index in 0 until sources.length()) {
                val source = sources.getJSONObject(index)
                append("\n\n[").append(source.getInt("id")).append("] ").appendLine(source.getString("title"))
                append(source.getString("site"))
                source.optString("excerpt").takeIf(String::isNotBlank)?.let { appendLine().append(it) }
            }
        }
        return try {
            when (val input = JSONTokener(raw).nextValue()) {
                is JSONObject -> evidence(input)
                is JSONArray -> buildString {
                    for (index in 0 until input.length()) {
                        val message = input.getJSONObject(index)
                        val content = message.getString("content")
                        if (index == 0) {
                            append(evidence(JSONObject(content)))
                        } else {
                            val label = if (message.getString("role") == "user") R.string.aeri_chat_you
                                else R.string.aeri_ai_chatgpt
                            append("\n\n").appendLine(context.getString(label)).append(content)
                        }
                    }
                }
                else -> raw
            }
        } catch (_: JSONException) { raw }
    }

    private fun showSearchDisclosure(show: Boolean) {
        moreDetail.visibility = if (show && searchMore != null) View.VISIBLE else View.GONE
    }

    private fun prepareQuestion(prepare: (String) -> Unit) {
        if (dock.visibility != View.VISIBLE) return
        val text = draft.text.toString().trim()
        if (text.isEmpty()) return
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(draft.windowToken, 0)
        dock.requestFocus()
        prepare(text)
        if (!preferences.reviewChatRequests) draft.text.clear()
    }

    private fun action(label: Int, primary: Boolean, click: () -> Unit) =
        AeriUi.text(context, 15f).apply {
            if (primary) setTextColor(AeriUi.onPill(context))
            gravity = Gravity.CENTER
            setText(label)
            setPaddingRelative(dp(12), dp(4), dp(12), dp(4))
            minimumHeight = dp(AeriUi.TARGET)
            background = AeriUi.ripple(context, if (primary) AeriUi.PILL else android.graphics.Color.TRANSPARENT, 24)
            isFocusable = true
            setOnClickWithHaptic { click() }
        }

    private fun question(): TextView = AeriUi.text(context, 16f).apply {
        setTextColor(AeriUi.onPill(context))
        setTextIsSelectable(true)
        background = AeriUi.surface(context, AeriUi.PILL, 18)
        setPaddingRelative(dp(14), dp(9), dp(14), dp(9))
    }

    private fun bubbleParams() = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
        gravity = Gravity.END
        marginStart = dp(20)
        topMargin = dp(12)
        bottomMargin = dp(8)
    }

    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun wide(top: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun dp(value: Int) = AeriUi.dp(context, value)
}

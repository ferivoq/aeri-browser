// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import org.chromium.chrome.browser.aeri.AeriUi.Icon
import java.text.DateFormat
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/** Searchable inbox of completed AI conversations, grouped by the local date of the last reply. */
internal class AeriConversationList(
    private val context: Context,
    initialQuery: String,
    private val queryChanged: (String) -> Unit,
    private val open: (AeriAiHistory.Item) -> Unit,
    private val options: (AeriAiHistory.Item) -> Unit,
) {
    val view = column()
    private val sections = column()
    private val field = AeriUi.librarySearchField(context, R.string.aeri_conversations_find).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setText(initialQuery)
        setSelection(length())
    }
    val searchBar = AeriUi.librarySearchBar(context, field)
    private val clear = AeriUi.button(context, Icon.CLOSE, R.string.aeri_clear_search) { field.text.clear() }
    private val empty = column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(18), dp(40), dp(18), dp(24))
    }
    private val emptyIcon = glyph(Icon.SPARKLE, 24)
    private val emptyTitle = AeriUi.text(context, 18f).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val emptyDetail = AeriUi.text(context, 14f, AeriUi.MUTED).apply { gravity = Gravity.CENTER }
    private data class Row(val view: View, val words: String)
    private data class Section(val view: View, val rows: List<Row>)
    private val indexed = mutableListOf<Section>()
    private val marks = Regex("\\p{M}+")
    private val whitespace = Regex("\\s+")
    private val date = DateFormat.getDateInstance(DateFormat.MEDIUM)
    private val time = android.text.format.DateFormat.getTimeFormat(context)

    init {
        searchBar.addView(clear, LinearLayout.LayoutParams(dp(AeriUi.TARGET), MATCH_PARENT))
        searchBar.visibility = View.GONE
        empty.addView(emptyIcon, LinearLayout.LayoutParams(dp(54), dp(54)))
        empty.addView(emptyTitle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        empty.addView(emptyDetail, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        empty.visibility = View.GONE
        view.addView(sections)
        view.addView(empty)
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: Editable?) {
                queryChanged(text.toString())
                filter()
            }
        })
    }

    fun submit(items: List<AeriAiHistory.Item>) {
        indexed.clear()
        sections.removeAllViews()
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        for ((day, talks) in items.groupBy { Instant.ofEpochMilli(it.updatedAt).atZone(zone).toLocalDate() }) {
            val section = column()
            sections.addView(section)
            section.addView(AeriUi.text(context, 13f, AeriUi.MUTED).apply {
                text = when (day) {
                    today -> context.getString(R.string.aeri_conversations_today)
                    today.minusDays(1) -> context.getString(R.string.aeri_conversations_yesterday)
                    else -> date.format(Date(talks.first().updatedAt))
                }
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPaddingRelative(dp(8), dp(12), dp(8), dp(4))
                ViewCompat.setAccessibilityHeading(this, true)
            })
            val rows = talks.map { item ->
                val type = context.getString(if (item.summary) R.string.aeri_page_summary else R.string.aeri_search_for_me)
                val row = conversationRow(item, type)
                section.addView(row)
                Row(row, normalize("${item.title} ${item.preview} $type"))
            }
            indexed.add(Section(section, rows))
        }
        searchBar.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        if (items.isEmpty() && field.length() > 0) field.text.clear()
        filter()
    }

    private fun conversationRow(item: AeriAiHistory.Item, type: String): View {
        val row = LinearLayout(context).apply { gravity = Gravity.TOP }
        val entry = LinearLayout(context).apply {
            setPaddingRelative(dp(8), dp(12), 0, dp(12))
            background = AeriUi.ripple(context, Color.TRANSPARENT, 18)
            isFocusable = true
            setOnClickWithHaptic { open(item) }
            setOnLongClickListener { options(item); true }
        }
        val icon = glyph(if (item.summary) Icon.READER else Icon.SEARCH, 18)
        entry.addView(icon, LinearLayout.LayoutParams(dp(36), dp(36)).apply {
            topMargin = dp(2)
            marginEnd = dp(12)
        })
        val copy = column()
        copy.addView(AeriUi.text(context, 17f).apply {
            text = item.title
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        if (item.preview.isNotBlank()) {
            copy.addView(AeriUi.text(context, 14f, AeriUi.MUTED).apply {
                text = if (item.turnCount == 0) item.preview
                    else context.getString(R.string.aeri_conversations_you_asked, item.preview)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(3) })
        }
        copy.addView(AeriUi.text(context, 12f, AeriUi.MUTED).apply {
            text = context.getString(R.string.aeri_bar_summary, type, time.format(Date(item.updatedAt)))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(5) })
        entry.addView(copy, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(entry, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(AeriUi.button(context, Icon.MORE, R.string.aeri_conversations_options) { options(item) }.apply {
            contentDescription = context.getString(R.string.aeri_conversations_item_options, item.title)
            setColorFilter(AeriUi.color(context, AeriUi.MUTED))
        }, LinearLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET)).apply { topMargin = dp(4) })
        return row
    }

    private fun filter() {
        val terms = normalize(field.text.toString()).trim().split(whitespace).filter(String::isNotEmpty)
        var any = false
        for (section in indexed) {
            var matches = false
            for (row in section.rows) {
                val visible = terms.all { it in row.words }
                row.view.visibility = if (visible) View.VISIBLE else View.GONE
                matches = matches || visible
            }
            section.view.visibility = if (matches) View.VISIBLE else View.GONE
            any = any || matches
        }
        clear.visibility = if (field.length() == 0) View.GONE else View.VISIBLE
        empty.visibility = if (any) View.GONE else View.VISIBLE
        if (!any) {
            val searching = indexed.isNotEmpty()
            emptyIcon.setImageDrawable(AeriUi.icon(context, if (searching) Icon.SEARCH else Icon.SPARKLE, 24))
            emptyTitle.setText(if (searching) R.string.aeri_conversations_no_match else R.string.aeri_conversations_empty_title)
            emptyDetail.setText(if (searching) R.string.aeri_conversations_find_detail else R.string.aeri_conversations_empty)
        }
    }

    private fun normalize(text: String) = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(marks, "")

    private fun glyph(icon: Icon, size: Int) = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER
        setImageDrawable(AeriUi.icon(context, icon, size))
        setColorFilter(AeriUi.onPill(context))
        background = AeriUi.surface(context, AeriUi.PILL, 16)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun dp(value: Int) = AeriUi.dp(context, value)
}

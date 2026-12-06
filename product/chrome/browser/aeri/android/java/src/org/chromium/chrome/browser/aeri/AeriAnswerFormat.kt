// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.View

/** Renders model output as native, selectable text. Only source IDs can create an action. */
internal object AeriAnswerFormat {
    enum class Style { HEADING, BOLD, ITALIC, BOLD_ITALIC, CODE, QUOTE, LIST, CITATION }
    data class Run(val style: Style, val start: Int, val end: Int, val value: Int = 0)
    data class Answer(val text: String, val runs: List<Run>)

    private val heading = Regex("""^(#{1,6})\s+(.+)$""")
    private val list = Regex("""^(\s*)([-*+•]|\d{1,5}[.)])\s+(.+)$""")
    private val fence = Regex("""^\s*(`{3,}|~{3,})(.*)$""")
    private val tableDivider = Regex(""":?-{3,}:?""")
    private val tokens = Regex(listOf(
        """\\(?<escaped>[\\`*_#>+.!()\[\]-])""",
        """(?<!`)(?<ticks>`{1,3})(?!`)(?<code>[^`]+?)\k<ticks>(?!`)""",
        """!?\[(?<label>[^\[\]]{1,256})\]\(""",
        """(?<![\p{L}\p{N}_])(?<underscore>_{1,3})(?=\S)(?<undertext>.+?)(?<=\S)\k<underscore>(?![\p{L}\p{N}_])""",
        """(?<asterisk>\*{1,3})(?=\S)(?<startext>.+?)(?<=\S)\k<asterisk>""",
        """(?<cites>\[\d{1,2}(?:,\s*\d{1,2}){0,14}])""",
    ).joinToString("|"))
    private val digits = Regex("""\d{1,2}""")

    fun parse(text: String): Answer = Parser().parse(AeriAi.displayText(text))

    private class Parser {
        val out = StringBuilder()
        val runs = mutableListOf<Run>()
        var spaceBefore = false

        private fun line(space: Boolean = false) {
            if (out.isNotEmpty()) out.append(if (space || spaceBefore) "\n\n" else "\n")
            spaceBefore = false
        }

        private fun mark(style: Style, start: Int, value: Int = 0) {
            if (out.length > start) runs.add(Run(style, start, out.length, value))
        }

        private fun inline(text: String, depth: Int = 0) {
            var end = 0
            while (end < text.length) {
                val match = tokens.find(text, end) ?: break
                out.append(text, end, match.range.first)
                end = match.range.last + 1
                val start = out.length
                val group = match.groups
                when {
                    group["escaped"] != null -> out.append(group["escaped"]!!.value)
                    group["code"] != null -> {
                        out.append(group["code"]!!.value)
                        mark(Style.CODE, start)
                    }
                    group["label"] != null -> {
                        // Read balanced parentheses in links, e.g. Wikipedia article URLs. Their
                        // destinations are never spans or inputs to openSource().
                        var close = end
                        var nesting = 1
                        while (close < text.length && close - end < 2048) {
                            val c = text[close++]
                            if (c.isWhitespace()) break
                            if (c == '(') nesting++
                            if (c == ')' && --nesting == 0) break
                        }
                        if (nesting == 0) {
                            out.append(group["label"]!!.value)
                            end = close
                        } else out.append(match.value)
                    }
                    group["cites"] != null -> {
                        out.append(match.value)
                        for (id in digits.findAll(match.value)) {
                            runs.add(Run(Style.CITATION, start + id.range.first, start + id.range.last + 1, id.value.toInt()))
                        }
                    }
                    else -> {
                        val delimiter = (group["underscore"] ?: group["asterisk"])!!.value
                        val contents = (group["undertext"] ?: group["startext"])!!.value
                        if (depth == 0) inline(contents, depth + 1) else out.append(contents)
                        val style = when (delimiter.length) {
                            1 -> Style.ITALIC
                            2 -> Style.BOLD
                            else -> Style.BOLD_ITALIC
                        }
                        mark(style, start)
                    }
                }
            }
            out.append(text, end, text.length)
        }

        private fun isDivider(line: String): Boolean {
            var count = 0
            for (ch in line) {
                if (ch == line.first()) count++ else if (!ch.isWhitespace()) return false
            }
            return count >= 3
        }

        private fun cells(line: String): List<String> = line.trim().removePrefix("|").removeSuffix("|").split('|').map(String::trim)

        // A wide table becomes one readable group per row, retaining every column label and value.
        private fun table(lines: List<String>, index: Int): Int {
            if (index + 2 >= lines.size || '|' !in lines[index] || '|' !in lines[index + 1]) return index
            val headers = cells(lines[index])
            val divider = cells(lines[index + 1])
            if (headers.size < 2 || headers.size != divider.size || !divider.all(tableDivider::matches)) return index
            var row = index + 2
            while (row < lines.size && '|' in lines[row]) {
                val values = cells(lines[row])
                if (values.size != headers.size) break
                for ((column, value) in values.withIndex()) {
                    line(space = column == 0)
                    val start = out.length
                    inline(headers[column])
                    mark(Style.BOLD, start)
                    out.append("  ·  ")
                    inline(value)
                }
                row++
            }
            if (row == index + 2) return index
            spaceBefore = true
            return row
        }

        fun parse(text: String): Answer {
            val lines = text.lines()
            var index = 0
            while (index < lines.size) {
                val raw = lines[index++]
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || (trimmed.first() in "-*_" && isDivider(trimmed))) {
                    spaceBefore = true
                    continue
                }
                val code = fence.matchEntire(raw)
                if (code != null) {
                    val opener = code.groupValues[1]
                    val startLine = index
                    while (index < lines.size) {
                        val close = lines[index].trim()
                        if (close.length >= opener.length && close.all { it == opener.first() }) break
                        index++
                    }
                    if (index > startLine) {
                        line(space = true)
                        val start = out.length
                        out.append(lines.subList(startLine, index).joinToString("\n"))
                        mark(Style.CODE, start)
                    }
                    index++
                    spaceBefore = true
                    continue
                }
                val afterTable = table(lines, index - 1)
                if (afterTable >= index) { index = afterTable; continue }
                val title = heading.matchEntire(trimmed)
                val item = list.matchEntire(raw)
                line(space = title != null)
                val start = out.length
                when {
                    title != null -> {
                        inline(title.groupValues[2])
                        mark(Style.HEADING, start, title.groupValues[1].length)
                    }
                    item != null -> {
                        val marker = item.groupValues[2]
                        out.append(if (marker.first().isDigit()) marker else "•").append("  ")
                        inline(item.groupValues[3])
                        mark(Style.LIST, start, item.groupValues[1].replace("\t", "  ").length.coerceAtMost(12))
                    }
                    trimmed.startsWith("> ") -> {
                        inline(trimmed.substring(2))
                        mark(Style.QUOTE, start)
                    }
                    else -> inline(trimmed)
                }
            }
            return Answer(out.toString(), runs)
        }
    }

    fun render(context: Context, text: String, sources: List<AeriResearch.Source> = emptyList(),
               openSource: ((String) -> Unit)? = null): CharSequence {
        val answer = parse(text)
        val styled = SpannableString(answer.text)
        val accent = AeriUi.accent(context)
        for (run in answer.runs) {
            fun span(value: Any) = styled.setSpan(value, run.start, run.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            when (run.style) {
                Style.HEADING -> {
                    span(RelativeSizeSpan(if (run.value <= 2) 1.16f else 1.06f))
                    span(StyleSpan(Typeface.BOLD))
                    span(ForegroundColorSpan(accent))
                }
                Style.BOLD -> span(StyleSpan(Typeface.BOLD))
                Style.ITALIC -> span(StyleSpan(Typeface.ITALIC))
                Style.BOLD_ITALIC -> span(StyleSpan(Typeface.BOLD_ITALIC))
                Style.CODE -> {
                    span(TypefaceSpan("monospace"))
                    span(RelativeSizeSpan(0.94f))
                    span(BackgroundColorSpan(AeriUi.color(context, AeriUi.GROUP)))
                }
                Style.QUOTE -> span(QuoteSpan(accent, AeriUi.dp(context, 2), AeriUi.dp(context, 10)))
                Style.LIST -> {
                    val indent = AeriUi.dp(context, run.value * 4)
                    span(LeadingMarginSpan.Standard(indent, indent + AeriUi.dp(context, 18)))
                }
                Style.CITATION -> {
                    val url = sources.getOrNull(run.value - 1)?.url ?: continue
                    if (openSource == null || AeriResearch.publicAddress(url) == null) continue
                    span(object : ClickableSpan() {
                        override fun updateDrawState(paint: TextPaint) {
                            paint.color = accent
                            paint.isUnderlineText = false
                        }
                        override fun onClick(widget: View) = openSource(url)
                    })
                }
            }
        }
        return styled
    }
}

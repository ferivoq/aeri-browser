// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.net.Uri
import android.text.Html
import android.text.TextUtils
import android.text.style.URLSpan
import org.chromium.url.GURL
import java.io.ByteArrayOutputStream
import java.io.IOException

internal object AeriPinsFile {
    private const val MAX_FILE_BYTES = 8 * 1024 * 1024
    private val whitespace = Regex("\\s+")
    private val treeTag = Regex("<!--.*?-->|<(/?)(a|dl|h3)(?=[\\s>])([^>]*)>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val href = Regex("(?<!\\S)href\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s]+))",
        RegexOption.IGNORE_CASE)

    private fun readHtml(resolver: ContentResolver, uri: Uri): String {
        val input = resolver.openInputStream(uri) ?: throw IOException("Could not open pins file")
        return input.use {
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (bytes.size() + count > MAX_FILE_BYTES) throw IOException("Pins file exceeds size limit")
                bytes.write(buffer, 0, count)
            }
            bytes.toString("UTF-8")
        }
    }

    fun read(resolver: ContentResolver, uri: Uri): List<AeriSettingsActions.Pin> {
        val document = Html.fromHtml(readHtml(resolver, uri), Html.FROM_HTML_MODE_LEGACY)
        val pins = linkedMapOf<String, AeriSettingsActions.Pin>()
        val links = document.getSpans(0, document.length, URLSpan::class.java)
            .sortedBy(document::getSpanStart)
        for (link in links) {
            val url = GURL(link.url)
            if (!url.isValid || (url.scheme != "https" && url.scheme != "http")) continue
            val title = document.subSequence(document.getSpanStart(link), document.getSpanEnd(link))
                .toString().replace(whitespace, " ").trim().ifEmpty { url.host }
            pins.putIfAbsent(url.spec, AeriSettingsActions.Pin(title, url.spec))
        }
        return pins.values.toList()
    }

    fun readBookmarks(resolver: ContentResolver, uri: Uri): List<AeriBookmarks.ImportEntry> {
        val html = readHtml(resolver, uri)
        val result = mutableListOf<AeriBookmarks.ImportEntry>()
        val parents = mutableListOf<Int?>()
        var pendingFolder: Int? = null
        var titleStart = 0
        var awaitingTitle: String? = null
        var address: String? = null
        for (tag in treeTag.findAll(html)) {
            val name = tag.groupValues[2].lowercase()
            val closing = tag.groupValues[1].isNotEmpty()
            when {
                name == "dl" && !closing -> {
                    if (parents.size >= 64) throw IOException("Bookmark folders are nested too deeply")
                    parents.add(pendingFolder ?: parents.lastOrNull())
                    pendingFolder = null
                }
                name == "dl" -> {
                    if (parents.isNotEmpty()) parents.removeAt(parents.lastIndex)
                    pendingFolder = null
                }
                (name == "a" || name == "h3") && !closing -> {
                    pendingFolder = null
                    awaitingTitle = name
                    titleStart = tag.range.last + 1
                    val attribute = if (name == "a") href.find(tag.groupValues[3]) else null
                    address = attribute?.groups?.let { groups ->
                        (groups[1] ?: groups[2] ?: groups[3])?.value?.take(8192)
                    }
                }
                closing && name == awaitingTitle -> {
                    awaitingTitle = null
                    val title = decode(html.substring(titleStart, minOf(titleStart + 8192, tag.range.first)))
                        .replace(whitespace, " ").trim().take(AeriBookmarks.MAX_TITLE)
                    val url = address?.let { decode(it).trim() }
                    val parent = parents.lastOrNull()
                    if (name == "h3" && title.isNotEmpty()) {
                        pendingFolder = result.size
                        result.add(AeriBookmarks.ImportEntry(parent, title, null))
                    } else if (url != null) {
                        val link = AeriBookmarks.link(url, title) ?: continue
                        result.add(AeriBookmarks.ImportEntry(parent, link.title, link.url))
                    }
                    // Fail before importing anything if the file exceeds the supported size.
                    if (result.size > AeriBookmarks.MAX_ENTRIES) throw IOException("Too many bookmarks")
                }
            }
        }
        return result
    }

    private fun decode(html: String): String = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString()

    @SuppressLint("UseKtx") // Chromium uses AndroidX Core without its Kotlin extensions.
    fun write(resolver: ContentResolver, uri: Uri, pins: List<AeriToolbar.Suggestion>) {
        val output = resolver.openOutputStream(uri, "wt") ?: throw IOException("Could not save pins file")
        output.bufferedWriter(Charsets.UTF_8).use { file ->
            file.appendLine("<!DOCTYPE NETSCAPE-Bookmark-file-1>")
            file.appendLine("<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">")
            file.appendLine("<TITLE>Aeri pins</TITLE>")
            file.appendLine("<H1>Aeri pins</H1>")
            file.appendLine("<DL><p>")
            for (pin in pins) {
                val url = TextUtils.htmlEncode(pin.value)
                val title = TextUtils.htmlEncode(pin.label)
                file.appendLine("    <DT><A HREF=\"$url\">$title</A>")
            }
            file.appendLine("</DL><p>")
        }
    }
}

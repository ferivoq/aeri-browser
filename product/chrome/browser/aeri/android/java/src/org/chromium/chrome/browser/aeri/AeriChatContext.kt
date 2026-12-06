// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** The exact evidence shown in the review and sent as a user message. */
internal object AeriChatContext {
    const val MAX_QUESTION = 1200
    private val addressInText = Regex("""(?i)\b(?:https?|file|content|chrome(?:-native)?|blob)://[^\s<>"']+""")
    private val publicSuffixShape = Regex("""(?:[a-z]{2,63}|xn--[a-z0-9-]{1,59})""")
    private val localSuffixes = setOf("localhost", "local", "internal", "intranet", "localdomain",
        "lan", "home", "corp", "arpa", "onion", "test", "example", "invalid")

    fun canSharePage(url: String): Boolean = site(url) != null

    private fun site(url: String): String? {
        if (url.length > 8192) return null
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return null
        }
        val port = when (uri.scheme?.lowercase(Locale.ROOT)) {
            "https" -> 443
            "http" -> 80
            else -> return null
        }
        if (uri.rawUserInfo != null || (uri.port != -1 && uri.port != port)) return null
        val host = uri.host?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return null
        val suffix = host.substringAfterLast('.')
        // Omit literals (including IPv6), single-label intranet names and special-use domains.
        return host.takeIf { host.contains('.') && host.length <= 253 &&
            suffix !in localSuffixes && publicSuffixShape.matches(suffix) }
    }

    private fun excerpt(raw: String, limit: Int): String {
        // Embedded absolute links can also carry signed paths, credentials or tracking parameters.
        val text = AeriAi.displayText(raw.take(limit * 2))
        return addressInText.replace(text) { site(it.value) ?: "[link omitted]" }.trim().take(limit)
    }

    private fun source(id: Int, site: String, title: String, text: String): JSONObject =
        JSONObject().put("id", id).put("site", site).put("title", excerpt(title, 200)).put("excerpt", text)

    fun summary(url: String, evidence: AeriAi.Evidence): String? {
        val site = site(url) ?: return null
        val text = excerpt(evidence.text, 8500).ifBlank { return null }
        return JSONObject().put("task", "summary")
            .put("sources", JSONArray().put(source(1, site, evidence.title, text))).toString()
    }

    fun research(query: String, sources: List<AeriResearch.Source>): String? {
        val question = excerpt(query, MAX_QUESTION).ifBlank { return null }
        val evidence = JSONArray()
        for ((index, item) in sources.take(5).withIndex()) {
            val site = site(item.url) ?: continue
            val text = excerpt(item.excerpt, 1700)
            if (text.isNotBlank()) evidence.put(source(index + 1, site, item.title, text))
        }
        if (evidence.length() == 0) return null
        return JSONObject().put("task", "research").put("question", question)
            .put("sources", evidence).toString()
    }

    fun saved(talk: AeriAiHistory.Talk): String {
        val sources = JSONArray()
        for ((index, item) in talk.sources.take(15).withIndex()) {
            val host = site(item.url) ?: continue
            sources.put(JSONObject().put("id", index + 1).put("site", host).put("title", excerpt(item.title, 200)))
        }
        return JSONObject().put("task", if (talk.item.summary) "summary" else "research")
            .put("basis", "saved_conversation")
            .put(if (talk.item.summary) "title" else "question", excerpt(talk.item.title, MAX_QUESTION))
            .put("sources", sources).toString()
    }

    fun savedTurn(text: String, assistant: Boolean) = excerpt(text, if (assistant) 4000 else MAX_QUESTION)

    fun addResearchSources(
        evidence: String, existing: List<AeriResearch.Source>, found: List<AeriResearch.Source>,
    ): Pair<String, List<AeriResearch.Source>>? {
        val payload = JSONObject(evidence)
        if (payload.getString("task") != "research" || existing.size >= 15) return null
        val rows = payload.getJSONArray("sources")
        val combined = existing.toMutableList()
        val seen = existing.mapNotNullTo(mutableSetOf()) { AeriResearch.sourceKey(it.url) }
        for (item in found.take(5)) {
            if (combined.size >= 15) break
            val site = site(item.url) ?: continue
            val body = excerpt(item.excerpt, 1700)
            val key = AeriResearch.sourceKey(item.url) ?: continue
            if (body.isBlank() || !seen.add(key)) continue
            rows.put(source(combined.size + 1, site, item.title, body))
            if (payload.toString().length > AeriChatClient.MAX_EVIDENCE) {
                rows.remove(rows.length() - 1)
                break
            }
            combined.add(item)
        }
        if (combined.size == existing.size) return null
        return payload.toString() to combined
    }
}

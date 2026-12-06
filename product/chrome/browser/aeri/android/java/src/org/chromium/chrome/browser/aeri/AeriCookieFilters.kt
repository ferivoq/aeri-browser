// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.util.LruCache
import java.io.File
import java.io.IOException

/** Standard CSS hide rules from the configured cookie-notice lists. */
internal class AeriCookieFilters private constructor(
    private val rules: List<Rule>,
    private val exceptions: List<Rule>,
) {
    private val byHost = LruCache<String, List<String>>(16)
    private data class Rule(val domains: List<String>, val selector: String) {
        fun matches(host: String): Boolean {
            for (domain in domains) {
                if (domain.startsWith('~') && domainMatches(host, domain.drop(1))) return false
            }
            return domains.none { !it.startsWith('~') } ||
                domains.any { !it.startsWith('~') && domainMatches(host, it) }
        }

        private fun domainMatches(host: String, domain: String) =
            host == domain || host.endsWith(".$domain")
    }

    fun forHost(host: String): List<String> {
        byHost.get(host)?.let { return it }
        val allowed = exceptions.asSequence().filter { it.matches(host) }.map(Rule::selector).toSet()
        val siteRules = rules.asSequence().filter { it.domains.isNotEmpty() && it.matches(host) }
        val generic = rules.asSequence().filter { it.domains.isEmpty() }
        return (siteRules.map(Rule::selector) + builtIn.asSequence() + generic.map(Rule::selector))
            .filterNot(allowed::contains).distinct().take(3000).toList()
            .also { byHost.put(host, it) }
    }

    companion object {
        private val domain = Regex("""~?[a-z\d.-]+""")
        private val builtIn = listOf(
            "#onetrust-banner-sdk", "#onetrust-pc-sdk", ".onetrust-pc-dark-filter",
            "#CybotCookiebotDialog", "#CybotCookiebotDialogBodyUnderlay", "#didomi-host",
            "#usercentrics-root", "#cookie-law-info-bar", "#moove_gdpr_cookie_info_bar",
        )

        fun empty() = AeriCookieFilters(emptyList(), emptyList())

        fun read(files: List<File>): AeriCookieFilters {
            val hide = mutableListOf<Rule>()
            val except = mutableListOf<Rule>()
            for (file in files) {
                try {
                    file.useLines { lines ->
                        for (line in lines) {
                            val separator = if ("#@#" in line) "#@#" else "##"
                            val parts = line.split(separator, limit = 2)
                            if (parts.size != 2) continue
                            val scope = parts[0].trim()
                            val selector = parts[1].trim()
                            if (selector.length !in 2..400 || selector.any { it in "{};\\" } ||
                                selector.startsWith('+') || selector.startsWith('@')) continue
                            val domains = if (scope.isEmpty()) emptyList() else scope.split(',')
                            if (domains.any { !domain.matches(it) }) continue
                            val target = if (separator == "#@#") except else hide
                            if (target.size < 30_000) target.add(Rule(domains, selector))
                        }
                    }
                } catch (_: IOException) {
                    // A list might be unavailable on the first launch.
                }
            }
            return AeriCookieFilters(hide, except)
        }
    }
}

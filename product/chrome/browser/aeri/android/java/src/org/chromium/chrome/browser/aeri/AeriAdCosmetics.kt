// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import org.json.JSONArray
import org.json.JSONObject

internal object AeriAdCosmetics {
    private const val MARKER = "data-aeri-ad-rule-hidden"
    private const val HIDE_RULE = "[$MARKER]{display:none!important}"

    fun updateScript(update: Array<String>): String {
        val css = update.first()
        val rules = update.drop(1)
        val stylesheet = if (rules.isEmpty()) css else css + "\n" + HIDE_RULE
        val setup = if (rules.isEmpty()) "null" else "($proceduralController)(${JSONArray(rules)})"
        return """
            state.adProcedural?.stop();
            state.ads.replaceSync(${JSONObject.quote(stylesheet)});
            state.adProcedural = $setup;
        """.trimIndent()
    }

    // Install an observer only on documents with matching procedural rules.
    // Declarative filters belong entirely to Chromium's CSS matcher.
    private val proceduralController = """
        values => {
            const rules = [];
            const attributes = new Set(['class', 'id']);
            for (let i = 0; i < values.length; i += 3) {
                const [selector, text, ancestor] = values.slice(i, i + 3);
                rules.push({ selector, text, ancestor, levels: Number(ancestor) || 0 });
                for (const field of [selector, ancestor]) {
                    for (const match of field.matchAll(/\[\s*([-\w]+)/g)) attributes.add(match[1]);
                }
            }
            const marker = '$MARKER';
            attributes.delete(marker);
            let hidden = new Set();
            let timer = null;
            let idle = null;

            const eligible = element => element && element !== document.body &&
                element !== document.documentElement;
            const containsText = (element, needle) => {
                const walker = document.createTreeWalker(element, NodeFilter.SHOW_TEXT);
                let text = '';
                for (let i = 0; i < 32 && text.length < 2048; i++) {
                    const node = walker.nextNode();
                    if (!node) break;
                    text += node.data.slice(0, 2048 - text.length);
                    if (text.includes(needle)) return true;
                }
                return false;
            };
            const scan = () => {
                const next = new Set();
                let remaining = 256;
                for (const { selector, text, ancestor, levels } of rules) {
                    if (!remaining) break;
                    try {
                        const matches = document.querySelectorAll(selector);
                        const count = Math.min(matches.length, 32, remaining);
                        remaining -= count;
                        for (let i = 0; i < count; i++) {
                            let element = matches[i];
                            if (!eligible(element) || (text && !containsText(element, text))) continue;
                            if (levels) {
                                for (let level = 0; level < levels && element; level++)
                                    element = element.parentElement;
                            } else if (ancestor) {
                                element = element.parentElement?.closest(ancestor);
                            }
                            if (eligible(element)) next.add(element);
                        }
                    } catch (_) {
                        // Leave unsupported selectors inactive.
                    }
                }
                for (const node of hidden) if (!next.has(node)) node.removeAttribute(marker);
                for (const node of next) if (!node.hasAttribute(marker)) node.setAttribute(marker, '');
                hidden = next;
            };
            const observer = new MutationObserver(() => {
                if (timer !== null || idle !== null) return;
                timer = setTimeout(() => {
                    timer = null;
                    idle = requestIdleCallback(() => {
                        idle = null;
                        scan();
                    }, { timeout: 500 });
                }, 200);
            });
            observer.observe(document, {
                subtree: true, childList: true, characterData: true,
                attributes: true, attributeFilter: [...attributes],
            });
            scan();
            return { stop() {
                observer.disconnect();
                if (timer !== null) clearTimeout(timer);
                if (idle !== null) cancelIdleCallback(idle);
                for (const node of hidden) node.removeAttribute(marker);
                hidden.clear();
            } };
        }
    """.trimIndent()
}

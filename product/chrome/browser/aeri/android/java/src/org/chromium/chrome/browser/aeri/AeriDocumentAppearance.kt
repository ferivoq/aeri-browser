// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal object AeriDocumentAppearance {
    fun script(
        origin: String,
        night: Boolean,
        selectors: List<String>,
        adUpdate: Array<String>?,
        hidden: List<String>,
        appearance: AeriSiteAppearance,
        context: Context,
        refresh: Boolean,
    ) = documentScript(origin, appearance, context, refresh, adUpdate,
        force = night || selectors.isNotEmpty() || adUpdate != null || hidden.isNotEmpty(), extra = """
            const bannerCss = ${JSONObject.quote(selectors.distinct()
                .filterNot { "/*" in it }
                .joinToString("\n") { it + "{display:none!important}" })};
            if (state.bannerCss !== bannerCss) {
                state.banners.replaceSync(bannerCss);
                state.bannerCss = bannerCss;
            }
            state.hidden.replaceSync('');
            for (const selector of ${JSONArray(hidden)}) {
                try {
                    if (CSS.supports('selector(' + selector + ')'))
                        state.hidden.insertRule(selector + '{display:none!important}');
                } catch (_) {}
            }
            if ($night && !state.shade?.isConnected) {
                const shade = document.createElement('div');
                shade.setAttribute('aria-hidden', 'true');
                const declarations = {
                    position: 'fixed', inset: '0', 'pointer-events': 'none',
                    'z-index': '2147483647', background: 'rgba(32,14,0,.28)',
                };
                for (const [name, value] of Object.entries(declarations)) {
                    shade.style.setProperty(name, value, 'important');
                }
                document.documentElement.append(shade);
                state.shade = shade;
            } else if (!$night) {
                state.shade?.remove();
                state.shade = null;
            }
    """.trimIndent())

    fun appearanceScript(origin: String, appearance: AeriSiteAppearance, context: Context) =
        documentScript(origin, appearance, context)

    private fun documentScript(
        origin: String,
        appearance: AeriSiteAppearance,
        context: Context,
        refresh: Boolean = false,
        adUpdate: Array<String>? = null,
        force: Boolean = false,
        extra: String = "",
    ): String {
        val font = JSONObject.quote(appearance.font.css)
        val tint = appearance.tint(context)
        val lightBase = appearance.base == AeriSiteAppearance.Base.LIGHT
        val recolor = tint != null || lightBase
        val scale = appearance.textSize / 100f
        return """
        (() => {
            if (location.origin !== ${JSONObject.quote(origin)} || !document.documentElement) return null;
            const topEdges = () => {
                const margin = Math.max(1, Math.floor(innerWidth / 40));
                return [document.elementsFromPoint(margin, 1),
                    document.elementsFromPoint(innerWidth - margin - 1, 1)];
            };
            const statusColor = () => {
                if (!$recolor) return null;
                const canvas = new OffscreenCanvas(1, 1);
                const pixel = canvas.getContext('2d', { willReadFrequently: true });
                if (!pixel) return null;
                const solidColor = nodes => {
                    for (const node of nodes) {
                        if (!node) continue;
                        pixel.clearRect(0, 0, 1, 1);
                        pixel.fillStyle = getComputedStyle(node).backgroundColor;
                        pixel.fillRect(0, 0, 1, 1);
                        const [r, g, b, a] = pixel.getImageData(0, 0, 1, 1).data;
                        if (a === 255) return (r << 16) | (g << 8) | b;
                    }
                    return null;
                };
                const [left, right] = topEdges().map(solidColor);
                return left !== null && left === right ? left : solidColor([document.body, document.documentElement]);
            };
            let state = globalThis.aeriDocumentAppearance;
            const font = $font;
            const tint = ${tint?.let(JSONObject::quote) ?: "null"};
            const lightBase = $lightBase;
            const scale = $scale;
            if (!state && !$force && !font && !$recolor && scale === 1) return statusColor();
            if (!state) {
                state = {
                    banners: new CSSStyleSheet(), hidden: new CSSStyleSheet(),
                    colors: new CSSStyleSheet(), text: new CSSStyleSheet(), ads: new CSSStyleSheet(),
                };
                globalThis.aeriDocumentAppearance = state;
                document.adoptedStyleSheets = [
                    ...document.adoptedStyleSheets, state.colors, state.text, state.banners,
                    state.ads, state.hidden
                ];
            }
            ${adUpdate?.let(AeriAdCosmetics::updateScript).orEmpty()}
            $extra

            ${if (recolor) """
                if (state.tintController && state.tintController.lightBase !== lightBase) {
                    state.tintController.stop();
                    state.tintController = null;
                }
                state.tintController ??= ($tintController)(state.colors, lightBase);
                state.tintController.update(tint, ${if (tint != null) appearance.strength / 100f else 0f},
                    ${appearance.brightness / 50f},
                    ${appearance.contrast / 50f}, ${appearance.saturation / 100f}, $refresh);
            """.trimIndent() else """
                state.tintController?.stop();
                state.tintController = null;
            """.trimIndent()}

            const selector = 'p,h1,h2,h3,h4,h5,h6,blockquote,figcaption,dd,dt,li,td,th,a,span,' +
                'div,section,article,main,label,em,strong,b,i,small,time';
            const excluded = 'svg,math,pre,code,button,input,textarea,select,[role="button"],[contenteditable],' +
                '[aria-hidden="true"],[class*="icon" i],[class*="symbol" i]';
            const sizeAttribute = 'data-aeri-text-size';
            const sizedSelector = '[' + sizeAttribute + ']';
            const budget = 1800;

            // Sample specified sizes only when needed. Changing the slider can then update
            // one CSS rule, and new content joins without rescanning the entire page.
            const measure = nodes => {
                const candidates = [];
                for (const node of nodes) {
                    if (candidates.length >= budget) break;
                    if (!node.isConnected || node.hasAttribute(sizeAttribute) || node.closest(excluded)) continue;
                    if (Array.from(node.childNodes).some(child =>
                        child.nodeType === Node.TEXT_NODE && child.textContent.trim()
                    )) candidates.push(node);
                }
                if (!candidates.length) return;
                const sizes = [];
                state.text.disabled = true;
                try {
                    for (const node of candidates) {
                        const style = getComputedStyle(node);
                        if (style.display === 'none' ||
                            /icon|material (?:symbols|icons)|fontawesome/i.test(style.fontFamily)) continue;
                        const value = parseFloat(style.fontSize);
                        if (value > 0) sizes.push([node, String(value)]);
                    }
                } finally {
                    state.text.disabled = false;
                }
                for (const [node, value] of sizes) node.setAttribute(sizeAttribute, value);
            };
            const watchNewText = () => {
                const pending = new Set();
                state.sizeObserver = new MutationObserver(records => {
                    for (const record of records) {
                        for (const node of record.addedNodes) {
                            if (pending.size >= budget) break;
                            if (node.nodeType === Node.TEXT_NODE && node.parentElement?.matches(selector)) {
                                if (!node.parentElement.hasAttribute(sizeAttribute)) pending.add(node.parentElement);
                            } else if (node.nodeType === Node.ELEMENT_NODE && !node.closest(excluded)) {
                                if (node.matches(selector)) pending.add(node);
                                for (const child of node.querySelectorAll(selector)) {
                                    if (pending.size >= budget) break;
                                    pending.add(child);
                                }
                            }
                        }
                    }
                    if (!state.sizeTimer && pending.size) {
                        state.sizeTimer = setTimeout(() => {
                            state.sizeTimer = null;
                            measure(pending);
                            pending.clear();
                        }, 240);
                    }
                });
                state.sizeObserver.observe(document.documentElement, { childList: true, subtree: true });
            };
            if ($refresh || state.scale !== scale || state.font !== font || (font && !state.sizeObserver)) {
                const adjustText = scale !== 1 || !!font;
                const resample = $refresh || !state.sizeObserver;
                state.scale = scale;
                state.font = font;
                if (!adjustText || resample) {
                    clearTimeout(state.sizeTimer);
                    state.sizeTimer = null;
                    state.sizeObserver?.disconnect();
                    state.sizeObserver = null;
                    for (const node of document.querySelectorAll(sizedSelector)) node.removeAttribute(sizeAttribute);
                }
                let declarations = '';
                if (font) declarations += 'font-family:' + font + '!important;';
                if (scale !== 1) declarations += 'font-size:calc(attr(' + sizeAttribute +
                    ' px) * ' + scale + ')!important;';
                state.text.replaceSync(adjustText ? ':root ' + sizedSelector + '{' + declarations + '}' : '');
                if (adjustText && resample) {
                    measure(document.querySelectorAll(selector));
                    watchNewText();
                }
            }
            return statusColor();
        })();
        """.trimIndent()
    }

    // Recolor the site's CSS paint properties. Sampling is bounded and runs only on a recolored
    // document. Slider updates change a single rule and never have to walk the page again.
    private val tintController = """
        (sheet, lightBase) => {
            const root = document.documentElement;
            const scheme = matchMedia('(prefers-color-scheme: dark)');
            const excluded = 'svg,math,img,video,audio,canvas,iframe,object,embed,picture';
            const properties = [
                ['background-color', 'backgroundColor', 'bg'],
                ['color', 'color', 'fg'],
                ...['top','right','bottom','left'].map(side => [
                    'border-' + side + '-color',
                    'border' + side[0].toUpperCase() + side.slice(1) + 'Color', side
                ]),
            ];
            const attribute = kind => 'data-aeri-tint-' + kind;
            const transparent = color => !color || color === 'transparent' ||
                color === 'rgba(0, 0, 0, 0)' || color.endsWith(' / 0)');
            const rules = properties.map(([css, _, kind]) => {
                const surface = kind === 'bg';
                const authored = 'attr(' + attribute(kind) + ' type(<color>))';
                // Light base also works on sites with a hard-coded dark palette.
                // Set separate ranges for surfaces, borders and text to retain contrast.
                const lightTone = surface ? 'max(l, .98 - l * .20)'
                    : kind === 'fg' ? 'min(l, 1 - l, .43)' : 'clamp(.62, l, .88)';
                const source = lightBase
                    ? 'oklab(from ' + authored + ' calc(' + lightTone + ') calc(a * .65) calc(b * .65) / alpha)'
                    : authored;
                // Keep the light/dark ordering of the original page. Apply more chroma to
                // surfaces and colored accents than to neutral text.
                const light = surface
                    ? 'l + (.62 - l) * var(--aeri-tint-amount) * .18 + var(--aeri-tint-light) * .12'
                    : 'l';
                const contrast = surface ? 'l - .56' : 'l - .50';
                const chroma = kind === 'fg'
                    ? 'var(--aeri-tint-amount) * min(.70, hypot(a,b) * 5 + .06)'
                    : 'var(--aeri-tint-amount) * ' + (surface ? '.83' : '.60');
                const mixed = 'oklab(from ' + source +
                    ' calc(clamp(0, ' + light + ' + (' + contrast +
                    ') * var(--aeri-tint-contrast) * .18, 1))' +
                    ' calc(a * var(--aeri-tint-retain) + var(--aeri-tint-a) * ' + chroma + ')' +
                    ' calc(b * var(--aeri-tint-retain) + var(--aeri-tint-b) * ' + chroma + ') / alpha)';
                // Chromium's Android root background also serves as a compositor fallback.
                // Pass bounded sRGB channels to that path even for very bright or dark tints.
                const color = 'rgb(from ' + mixed +
                    ' clamp(0,r,255) clamp(0,g,255) clamp(0,b,255) / alpha)';
                const attr = '[' + attribute(kind) + ']';
                return ':root' + attr + ',:root ' + attr + '{' + css + ':' + color + '!important}';
            });
            sheet.replaceSync((lightBase ? ':root{color-scheme:only light!important}' : ':root{}') + rules.join(''));
            const parameters = sheet.cssRules[0].style;
            const pending = new Set();
            let walker = null;
            let idle = null;
            let visited = 0;
            let body;
            let key = '';
            const queueLimit = 280;
            const scanLimit = 6500;

            const paint = nodes => {
                if (!nodes.length) return;
                const changes = [];
                sheet.disabled = true;
                try {
                    for (const node of nodes) {
                        if (!node.isConnected || node.closest(excluded)) continue;
                        const style = getComputedStyle(node);
                        if (style.display === 'none') continue;
                        const colors = [];
                        for (const [_, js, kind] of properties) {
                            let color = style[js];
                            if (kind === 'bg' && node === root && transparent(color)) {
                                const bodyColor = document.body && getComputedStyle(document.body).backgroundColor;
                                color = transparent(bodyColor) ? 'Canvas' : bodyColor;
                            } else if (kind !== 'bg' && kind !== 'fg' &&
                                style[js.replace(/Color$/, 'Width')] === '0px') {
                                color = null;
                            }
                            colors.push([attribute(kind), transparent(color) ? null : color]);
                        }
                        changes.push([node, colors]);
                    }
                } finally {
                    sheet.disabled = false;
                }
                for (const [node, colors] of changes) {
                    for (const [name, color] of colors) {
                        if (color === null) node.removeAttribute(name);
                        else if (node.getAttribute(name) !== color) node.setAttribute(name, color);
                    }
                }
            };

            const drain = (leading = []) => {
                idle = null;
                const nodes = new Set(leading);
                while (nodes.size < 120 && visited < scanLimit) {
                    if (!walker) {
                        const next = pending.values().next().value;
                        if (!next) break;
                        pending.delete(next);
                        walker = document.createTreeWalker(next, NodeFilter.SHOW_ELEMENT);
                        nodes.add(next);
                        visited++;
                    } else {
                        const next = walker.nextNode();
                        if (!next) { walker = null; continue; }
                        nodes.add(next);
                        visited++;
                    }
                }
                paint([...nodes]);
                if (visited >= scanLimit) {
                    pending.clear();
                    walker = null;
                    visited = 0;
                }
                if (pending.size || walker) schedule();
            };
            const schedule = () => {
                if (idle === null) idle = requestIdleCallback(() => drain(), { timeout: 160 });
            };
            const rescan = () => {
                if (idle !== null) cancelIdleCallback(idle);
                pending.clear();
                pending.add(root);
                visited = 0;
                walker = null;
                // Recolor the visible edge before handing the rest of the scan to idle work.
                drain(topEdges().flat());
            };
            const observe = records => {
                for (const record of records) {
                    if (pending.size >= queueLimit) break;
                    if (record.type === 'attributes') pending.add(record.target);
                    else if (record.target.nodeName === 'STYLE') pending.add(root);
                    else for (const node of record.addedNodes) {
                        if (pending.size >= queueLimit) break;
                        if (node.nodeType === Node.ELEMENT_NODE) pending.add(node);
                    }
                }
                if (pending.size) {
                    if (!walker) visited = 0;
                    schedule();
                }
            };
            const observer = new MutationObserver(observe);
            const onStyleLoad = event => {
                if (event.target.matches?.('link[rel~="stylesheet"]')) rescan();
            };
            observer.observe(root, {
                subtree: true, childList: true, attributes: true, attributeFilter: ['class', 'style']
            });
            scheme.addEventListener('change', rescan);
            document.addEventListener('load', onStyleLoad, true);

            function oklabAccent(hex) {
                const channels = hex.slice(1).match(/../g).map(hex => {
                    const c = parseInt(hex, 16) / 255;
                    return c <= .04045 ? c / 12.92 : ((c + .055) / 1.055) ** 2.4;
                });
                const [r, g, b] = channels;
                const l = Math.cbrt(.4122214708*r + .5363325363*g + .0514459929*b);
                const m = Math.cbrt(.2119034982*r + .6806995451*g + .1073969566*b);
                const s = Math.cbrt(.0883024619*r + .2817188376*g + .6299787005*b);
                return [1.9779984951*l - 2.4285922050*m + .4505937099*s,
                    .0259040371*l + .7827717662*m - .8086757660*s];
            }
            return {
                lightBase,
                update(color, amount, brightness, contrast, saturation, refresh) {
                    const next = [color, amount, brightness, contrast, saturation].join(':');
                    if (next !== key) {
                        key = next;
                        const [a, b] = color ? oklabAccent(color) : [0, 0];
                        parameters.setProperty('--aeri-tint-a', a);
                        parameters.setProperty('--aeri-tint-b', b);
                        parameters.setProperty('--aeri-tint-amount', amount);
                        parameters.setProperty('--aeri-tint-light', brightness * amount);
                        parameters.setProperty('--aeri-tint-contrast', contrast * amount);
                        parameters.setProperty('--aeri-tint-retain', 1 - amount * (1 - saturation));
                    }
                    if (body !== document.body || refresh) {
                        body = document.body;
                        rescan();
                    }
                },
                stop() {
                    if (idle !== null) cancelIdleCallback(idle);
                    observer.disconnect();
                    scheme.removeEventListener('change', rescan);
                    document.removeEventListener('load', onStyleLoad, true);
                    sheet.replaceSync('');
                    for (const [_, _js, kind] of properties) {
                        const name = attribute(kind);
                        for (const node of document.querySelectorAll('[' + name + ']'))
                            node.removeAttribute(name);
                    }
                },
            };
        }
    """.trimIndent()
}

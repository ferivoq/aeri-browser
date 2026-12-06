// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import android.graphics.Color
import java.util.Locale
import org.json.JSONObject

/** A per-origin override. A null accent follows Aeri's current theme. */
internal data class AeriSiteAppearance(
    val theme: Theme = Theme.ORIGINAL,
    val accent: Int? = null,
    val strength: Int = 100,
    val font: Font = Font.ORIGINAL,
    val textSize: Int = 100,
    val tintBase: Base = Base.ORIGINAL,
    val brightness: Int = 0,
    val contrast: Int = 0,
    val saturation: Int = 65,
) {
    enum class Theme(val label: Int) {
        ORIGINAL(R.string.aeri_site_appearance_original),
        TINT(R.string.aeri_site_appearance_tint),
        DARK(R.string.aeri_site_appearance_dark),
        LIGHT(R.string.aeri_site_appearance_light),
    }

    enum class Base(val label: Int) {
        ORIGINAL(R.string.aeri_site_color_original_base),
        LIGHT(R.string.aeri_site_color_light_base),
        DARK(R.string.aeri_site_color_dark_base),
    }

    enum class Font(val label: Int, val css: String) {
        ORIGINAL(R.string.aeri_site_appearance_original, ""),
        SANS(R.string.aeri_reader_sans, "system-ui, sans-serif"),
        SERIF(R.string.aeri_reader_serif, "Georgia, serif"),
        MONO(R.string.aeri_reader_mono, "monospace"),
    }

    fun tint(context: Context): String? =
        if (theme == Theme.TINT && strength > 0) hex(accent ?: AeriUi.accent(context)) else null

    val base: Base
        get() = when (theme) {
            Theme.ORIGINAL -> Base.ORIGINAL
            Theme.TINT -> tintBase
            Theme.LIGHT -> Base.LIGHT
            Theme.DARK -> Base.DARK
        }

    fun encode() = JSONObject().apply {
        put("theme", theme.name)
        accent?.let { put("accent", it) }
        put("strength", strength)
        put("font", font.name)
        put("textSize", textSize)
        put("tintBase", tintBase.name)
        put("brightness", brightness)
        put("contrast", contrast)
        put("saturation", saturation)
    }.toString()

    companion object {
        val DEFAULT = AeriSiteAppearance()

        fun decode(value: String?): AeriSiteAppearance {
            if (value == null) return DEFAULT
            val data = runCatching { JSONObject(value) }.getOrNull() ?: return DEFAULT
            return AeriSiteAppearance(
                theme = Theme.entries.find { it.name == data.optString("theme") }
                    ?: if (data.optBoolean("tinted")) Theme.TINT else Theme.ORIGINAL,
                accent = if (data.has("accent")) data.optInt("accent") or Color.BLACK else null,
                strength = data.optInt("strength", DEFAULT.strength).coerceIn(0, 100),
                font = Font.entries.find { it.name == data.optString("font") } ?: Font.ORIGINAL,
                textSize = data.optInt("textSize", 100).coerceIn(80, 160),
                tintBase = Base.entries.find { it.name == data.optString("tintBase") }
                    ?: if (data.optBoolean("darkTint")) Base.DARK else Base.ORIGINAL,
                brightness = data.optInt("brightness", DEFAULT.brightness).coerceIn(-50, 50),
                contrast = data.optInt("contrast", DEFAULT.contrast).coerceIn(-50, 50),
                saturation = data.optInt("saturation", DEFAULT.saturation).coerceIn(0, 100),
            )
        }

        fun hex(color: Int) = String.format(Locale.ROOT, "#%06x", color and 0xffffff)
    }
}

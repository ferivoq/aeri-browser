// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.content.Context
import org.json.JSONArray

@SuppressLint("UseKtx") // The Chromium target uses the Java AndroidX Core library.
internal class AeriPreferences(context: Context) {
    private val preferences = context.getSharedPreferences("aeri_appearance", Context.MODE_PRIVATE)

    val setupCompleted: Boolean
        get() = preferences.getBoolean("setup_completed", false)

    val setupStep: Int?
        get() = preferences.getInt("setup_step", -1).takeIf { it >= 0 }

    fun saveSetupStep(step: Int) {
        preferences.edit().putInt("setup_step", step).apply()
    }

    fun completeSetup() {
        preferences.edit().putBoolean("setup_completed", true).remove("setup_step").apply()
    }

    var pinOrder: List<String>
        get() {
            val saved = JSONArray(preferences.getString("pin_order", "[]") ?: "[]")
            return List(saved.length()) { saved.getString(it) }
        }
        set(value) = preferences.edit().putString("pin_order", JSONArray(value).toString()).apply()

    fun orderedPins(pins: List<AeriToolbar.Suggestion>): List<AeriToolbar.Suggestion> {
        val byUrl = pins.associateBy { it.value }.toMutableMap()
        val ordered = pinOrder.mapNotNull { byUrl.remove(it) }
        return ordered + byUrl.values
    }

    var wallpaperColors: Boolean
        get() = preferences.getBoolean("wallpaper_colors", false)
        set(value) = preferences.edit().putBoolean("wallpaper_colors", value).apply()

    enum class BarStyle(val label: Int) {
        CLASSIC(R.string.aeri_bar_classic), FLOATING(R.string.aeri_bar_floating),
    }

    enum class BarVisibility(val label: Int) {
        FIXED(R.string.aeri_bar_always_show),
        ADDRESS_PILL(R.string.aeri_bar_keep_address),
        HIDDEN(R.string.aeri_bar_hide_on_scroll),
    }

    var barStyle: BarStyle
        get() = if (preferences.getBoolean("floating_bottom_bar", false)) BarStyle.FLOATING else BarStyle.CLASSIC
        set(value) = preferences.edit().putBoolean("floating_bottom_bar", value == BarStyle.FLOATING).apply()

    var barVisibility: BarVisibility
        get() = if (barStyle == BarStyle.FLOATING) {
            val stored = preferences.getString("floating_bar_visibility", null)
            BarVisibility.entries.firstOrNull { it.name == stored } ?: BarVisibility.ADDRESS_PILL
        } else {
            if (preferences.getBoolean("keep_bottom_bar_visible", false)) BarVisibility.FIXED else BarVisibility.HIDDEN
        }
        set(value) {
            val edit = preferences.edit()
            if (barStyle == BarStyle.FLOATING) edit.putString("floating_bar_visibility", value.name)
            else edit.putBoolean("keep_bottom_bar_visible", value == BarVisibility.FIXED)
            edit.apply()
        }

    var hideOptionalToasts: Boolean
        get() = preferences.getBoolean("hide_optional_toasts", true)
        set(value) = preferences.edit().putBoolean("hide_optional_toasts", value).apply()

    enum class AiProvider(val label: Int) {
        ON_DEVICE(R.string.aeri_ai_on_device), CHATGPT(R.string.aeri_ai_chatgpt),
    }

    var aiProvider: AiProvider
        get() {
            val stored = preferences.getString("ai_provider", null)
            return AiProvider.entries.firstOrNull { it.name == stored } ?: AiProvider.ON_DEVICE
        }
        set(value) = preferences.edit().putString("ai_provider", value.name).apply()

    var chatModel: String?
        get() = preferences.getString("chatgpt_model", null)
        set(value) = preferences.edit().putString("chatgpt_model", value).apply()

    var reviewChatRequests: Boolean
        get() = preferences.getBoolean("chatgpt_review_requests", true)
        set(value) = preferences.edit().putBoolean("chatgpt_review_requests", value).apply()

    var summarizePages: Boolean
        get() = preferences.getBoolean("ai_summarize_pages", true)
        set(value) = preferences.edit().putBoolean("ai_summarize_pages", value).apply()

    var skipTranslateDisclosure: Boolean
        get() = preferences.getBoolean("skip_translate_disclosure", false)
        set(value) = preferences.edit().putBoolean("skip_translate_disclosure", value).apply()

    var searchForMe: Boolean
        get() = preferences.getBoolean("ai_search_for_me", true)
        set(value) = preferences.edit().putBoolean("ai_search_for_me", value).apply()
}

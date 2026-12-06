// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.content.Context
import org.chromium.chrome.browser.profiles.Profile
import org.chromium.chrome.browser.profiles.ProfileManager
import org.chromium.url.GURL

/** Aeri's presentation and filtering overrides. Browser permissions live in the Chromium profile. */
@SuppressLint("UseKtx")
internal class AeriSitePolicy(context: Context) {
    enum class Option(val bit: Int) {
        ADS(1), TRACKERS(2), COOKIE_NOTICES(4), NIGHT_SHADE(8), KEEP_LINKS(64),
    }

    enum class BottomBar(val bit: Int) { BROWSER_DEFAULT(0), ALWAYS_VISIBLE(16), COLLAPSE(32) }

    class Site(val origin: String, val privateMode: Boolean)

    private val prefs = context.getSharedPreferences("aeri_site_options", Context.MODE_PRIVATE)
    private val appearances = context.getSharedPreferences("aeri_site_appearance", Context.MODE_PRIVATE)
    private val privateAppearances = mutableMapOf<String, AeriSiteAppearance>()
    private val privateOptions = mutableMapOf<String, Int>()

    init {
        for ((origin, value) in prefs.all) {
            if (value is Int) AeriAdBlockBridge.setSiteOptions(origin, false, value and FILTER_BITS)
        }
        ProfileManager.addObserver(object : ProfileManager.Observer {
            override fun onProfileAdded(profile: Profile) = Unit
            override fun onProfileDestroyed(profile: Profile) {
                if (!profile.isOffTheRecord) return
                privateOptions.keys.forEach { origin ->
                    AeriAdBlockBridge.setSiteOptions(origin, true, DEFAULT_OPTIONS)
                }
                privateOptions.clear()
                privateAppearances.clear()
            }
        })
    }

    fun site(url: GURL, privateMode: Boolean): Site? {
        if (url.scheme != "http" && url.scheme != "https") return null
        return Site(url.origin.spec, privateMode)
    }

    fun appearance(site: Site): AeriSiteAppearance = if (site.privateMode) {
        privateAppearances[site.origin] ?: AeriSiteAppearance.DEFAULT
    } else {
        AeriSiteAppearance.decode(appearances.getString(site.origin, null))
    }

    fun setAppearance(site: Site, value: AeriSiteAppearance) {
        if (site.privateMode) {
            if (value == AeriSiteAppearance.DEFAULT) privateAppearances.remove(site.origin)
            else privateAppearances[site.origin] = value
        } else {
            appearances.edit().apply {
                if (value == AeriSiteAppearance.DEFAULT) remove(site.origin)
                else putString(site.origin, value.encode())
            }.apply()
        }
    }

    private fun options(site: Site) = if (site.privateMode) {
        privateOptions[site.origin] ?: DEFAULT_OPTIONS
    } else {
        prefs.getInt(site.origin, DEFAULT_OPTIONS)
    }

    fun enabled(site: Site, option: Option) = options(site) and option.bit != 0

    fun set(site: Site, option: Option, enabled: Boolean) {
        val before = options(site)
        save(site, if (enabled) before or option.bit else before and option.bit.inv())
    }

    fun bottomBar(site: Site?) = if (site == null) BottomBar.BROWSER_DEFAULT else {
        val bits = options(site) and BAR_BITS
        BottomBar.entries.firstOrNull { it.bit == bits } ?: BottomBar.BROWSER_DEFAULT
    }

    fun setBottomBar(site: Site, value: BottomBar) {
        save(site, (options(site) and BAR_BITS.inv()) or value.bit)
    }

    fun backupOverrides(): Map<String, Int> = prefs.all.mapNotNull { (origin, value) ->
        (value as? Int)?.let { origin to it }
    }.toMap()

    fun restoreOverrides(overrides: Map<String, Int>) {
        for ((origin, value) in overrides) {
            val target = site(GURL(origin), privateMode = false) ?: continue
            if (target.origin != origin || value !in 0..KNOWN_BITS || value and BAR_BITS == BAR_BITS) continue
            save(target, value)
        }
    }

    private fun save(site: Site, options: Int) {
        if (site.privateMode) {
            if (options == DEFAULT_OPTIONS) privateOptions.remove(site.origin)
            else privateOptions[site.origin] = options
        } else {
            prefs.edit().apply {
                if (options == DEFAULT_OPTIONS) remove(site.origin) else putInt(site.origin, options)
            }.apply()
        }
        AeriAdBlockBridge.setSiteOptions(site.origin, site.privateMode, options and FILTER_BITS)
    }

    companion object {
        private const val DEFAULT_OPTIONS = 3
        private const val FILTER_BITS = 7
        private const val BAR_BITS = 48
        private const val KNOWN_BITS = 127
        private var instance: AeriSitePolicy? = null

        @JvmStatic
        fun keepsLinks(context: Context, url: GURL, privateMode: Boolean): Boolean {
            val policy = get(context)
            val site = policy.site(url, privateMode) ?: return false
            return policy.enabled(site, Option.KEEP_LINKS)
        }

        fun get(context: Context): AeriSitePolicy = instance ?: AeriSitePolicy(context.applicationContext)
            .also { instance = it }
    }
}

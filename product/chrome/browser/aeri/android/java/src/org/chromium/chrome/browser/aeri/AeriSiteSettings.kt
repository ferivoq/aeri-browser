// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.Switch
import org.chromium.chrome.browser.tab.Tab
import org.chromium.chrome.browser.aeri.AeriUi.Icon
import org.chromium.components.browser_ui.bottomsheet.BottomSheetController
import org.chromium.components.browser_ui.site_settings.ContentSettingsResources
import org.chromium.components.browser_ui.site_settings.GeolocationSetting
import org.chromium.components.browser_ui.site_settings.PermissionInfo
import org.chromium.components.browser_ui.site_settings.SingleWebsiteSettings
import org.chromium.components.browser_ui.site_settings.SiteDataCleaner
import org.chromium.components.browser_ui.site_settings.SiteSettingsCategory
import org.chromium.components.browser_ui.site_settings.SiteSettingsDelegate
import org.chromium.components.browser_ui.site_settings.WebsiteAddress
import org.chromium.components.browser_ui.site_settings.WebsitePermissionsFetcher
import org.chromium.components.browser_ui.site_settings.WebsitePreferenceBridge
import org.chromium.components.content_settings.ContentSetting
import org.chromium.components.content_settings.ContentSettingsType
import org.chromium.components.permissions.PermissionUtil
import org.chromium.url.GURL

internal class AeriSiteSettings(
    private val context: Activity,
    private val sheets: BottomSheetController,
    private val tab: Tab,
    private val site: AeriSitePolicy.Site,
    private val policy: AeriSitePolicy,
    private val blocker: AeriAdBlock,
    private val elementRules: AeriElementRules,
    private val siteSettingsDelegate: SiteSettingsDelegate,
    private val isCurrent: () -> Boolean,
    private val openSiteAppearance: (() -> Unit)?,
    private val appearanceChanged: () -> Unit,
    private val barChanged: () -> Unit,
    private val onClose: () -> Unit,
) : AeriPageSheet(context, R.string.aeri_site_settings, R.string.aeri_site_settings_closed) {
    private enum class Permission(val label: Int, val setting: Int) {
        DEFAULT(R.string.aeri_site_default, ContentSetting.DEFAULT),
        ALLOW(R.string.aeri_site_allow, ContentSetting.ALLOW),
        BLOCK(R.string.aeri_site_block, ContentSetting.BLOCK),
    }

    private val origin = GURL(site.origin)
    private var menu: PopupWindow? = null
    private var confirmation: AeriModalSheet? = null
    private var clearing = false
    private var closed = false
    private val clearStatus = AeriUi.text(context, 13f, AeriUi.MUTED).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPaddingRelative(dp(14), dp(8), dp(14), 0)
    }
    private val clearData = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(AeriUi.TARGET)
        setPaddingRelative(dp(14), dp(6), dp(14), dp(6))
        background = AeriUi.ripple(context, AeriUi.GROUP, 16)
        addView(ImageView(context).apply {
            setImageDrawable(AeriUi.icon(context, Icon.DELETE))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) })
        addView(AeriUi.text(context, 15f).apply { setText(R.string.aeri_site_clear_data) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        isFocusable = true
        setOnClickWithHaptic { confirmClearSiteData() }
    }

    private val reload = AeriUi.text(context, 15f).apply {
        setText(R.string.aeri_site_reload)
        minHeight = dp(AeriUi.TARGET)
        gravity = Gravity.CENTER
        background = AeriUi.ripple(context, AeriUi.PILL, 24)
        isFocusable = true
        visibility = View.GONE
        setOnClickWithHaptic {
            if (isCurrent()) {
                dismiss()
                tab.reload()
            }
        }
    }

    init {
        body.addView(AeriUi.text(context, 16f).apply {
            text = origin.host
            contentDescription = context.getString(R.string.aeri_site_option_label,
                context.getString(R.string.aeri_site_settings), origin.host)
            isAccessibilityHeading = true
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPaddingRelative(dp(16), 0, dp(16), 0)
            background = AeriUi.surface(context, AeriUi.FIELD, 28)
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(AeriUi.TARGET)))

        AeriUi.enable(clearData, canClearSiteData())
        body.addView(clearData, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(AeriUi.GAP)
        })
        body.addView(clearStatus, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val appearance = section(R.string.aeri_site_appearance)
        openSiteAppearance?.let { open ->
            addRow(appearance, AeriUi.text(context, 15f).apply {
                setText(R.string.aeri_site_appearance_title)
                setPaddingRelative(dp(16), 0, dp(16), 0)
                minimumHeight = dp(AeriUi.TARGET)
                background = AeriUi.ripple(context, Color.TRANSPARENT, 0)
                isFocusable = true
                setOnClickWithHaptic {
                    if (isCurrent()) {
                        dismiss()
                        open()
                    }
                }
            })
        }
        toggle(appearance, Icon.EYES, R.string.aeri_site_night_shade, AeriSitePolicy.Option.NIGHT_SHADE) {
            appearanceChanged()
        }
        val barLabels = listOf(R.string.aeri_site_default, R.string.aeri_site_bar_always, R.string.aeri_site_bar_collapse)
        choices(appearance, Icon.DESKTOP.drawableId, R.string.aeri_bottom_bar, barLabels,
            { policy.bottomBar(site).ordinal }) { index ->
            policy.setBottomBar(site, AeriSitePolicy.BottomBar.entries[index])
            barChanged()
        }

        val links = section(R.string.aeri_site_link_handling)
        toggle(links, Icon.LINK, R.string.aeri_site_keep_links, AeriSitePolicy.Option.KEEP_LINKS) {}

        if (elementRules.selectors(site).isNotEmpty()) {
            showHiddenElements(section(R.string.aeri_zap_hidden_elements))
        }

        val blocking = section(R.string.aeri_content_blocking)
        toggle(blocking, Icon.SHIELD, R.string.aeri_site_block_ads, AeriSitePolicy.Option.ADS, blocker.enabled) {
            reload.visibility = View.VISIBLE
        }
        toggle(blocking, Icon.SHIELD, R.string.aeri_site_block_trackers, AeriSitePolicy.Option.TRACKERS, blocker.enabled) {
            reload.visibility = View.VISIBLE
        }
        toggle(blocking, Icon.GLOBE, R.string.aeri_site_block_cookie_notices, AeriSitePolicy.Option.COOKIE_NOTICES) {
            appearanceChanged()
            reload.visibility = View.VISIBLE
        }
        if (!blocker.enabled) {
            body.addView(AeriUi.text(context, 13f, AeriUi.MUTED).apply {
                setText(R.string.aeri_site_blocking_disabled)
                setPaddingRelative(dp(14), dp(8), dp(14), 0)
            })
        }
        body.addView(reload, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(AeriUi.GAP)
        })

        val permissions = section(R.string.aeri_site_permissions)
        permission(permissions, R.string.aeri_site_camera, ContentSettingsType.MEDIASTREAM_CAMERA, true)
        permission(permissions, R.string.aeri_site_microphone, ContentSettingsType.MEDIASTREAM_MIC, true)
        permission(permissions, R.string.aeri_site_location, PermissionUtil.getGeolocationType(), true)
        permission(permissions, R.string.aeri_site_notifications, ContentSettingsType.NOTIFICATIONS, true)
        permission(permissions, R.string.aeri_site_cookies, ContentSettingsType.COOKIES)
        permission(permissions, R.string.aeri_site_popups, ContentSettingsType.POPUPS)
        permission(permissions, R.string.aeri_site_javascript, ContentSettingsType.JAVASCRIPT)
        permission(permissions, R.string.aeri_site_sound, ContentSettingsType.SOUND)
    }

    fun dismiss() = sheets.hideContent(this, /* animate= */ false)

    override fun destroy() {
        closed = true
        menu?.dismiss()
        confirmation?.dismiss(animate = false)
        onClose()
    }

    private fun canClearSiteData(): Boolean =
        isCurrent() && !tab.profile.shutdownStarted() &&
            !WebsitePreferenceBridge.isCookieDeletionDisabled(tab.profile, site.origin)

    private fun confirmClearSiteData() {
        if (clearing || confirmation != null || !canClearSiteData()) return
        val prompt = AeriModalSheet(context, R.string.aeri_site_clear_data) { confirmation = null }
        confirmation = prompt
        prompt.body.setPaddingRelative(dp(AeriUi.MARGIN), dp(AeriUi.MARGIN), dp(AeriUi.MARGIN), dp(AeriUi.GAP))
        prompt.body.addView(AeriUi.text(context, 18f).apply {
            setText(R.string.aeri_site_clear_data)
            isAccessibilityHeading = true
        })
        prompt.body.addView(AeriUi.text(context, 15f, AeriUi.MUTED).apply {
            text = context.getString(R.string.aeri_site_clear_data_prompt, origin.host)
            setPadding(0, dp(AeriUi.GAP), 0, dp(AeriUi.GAP))
        })
        prompt.body.addView(LinearLayout(context).apply {
            gravity = Gravity.END
            addView(confirmationButton(R.string.aeri_cancel, Color.TRANSPARENT) {
                prompt.dismiss()
            })
            addView(confirmationButton(R.string.aeri_clear, AeriUi.PILL) {
                prompt.dismiss(animate = false)
                clearSiteData()
            })
        })
        if (!prompt.show()) confirmation = null
    }

    private fun confirmationButton(label: Int, color: Int, action: () -> Unit) = AeriUi.text(context, 15f).apply {
        setText(label)
        minimumHeight = dp(AeriUi.TARGET)
        gravity = Gravity.CENTER
        setPaddingRelative(dp(16), 0, dp(16), 0)
        background = AeriUi.ripple(context, color, 24)
        isFocusable = true
        setOnClickWithHaptic { action() }
    }

    private fun clearSiteData() {
        if (clearing || !canClearSiteData()) return
        val profile = tab.profile
        val address = WebsiteAddress.create(site.origin) ?: return
        val category = SiteSettingsCategory.createFromType(profile, SiteSettingsCategory.Type.USE_STORAGE)
        clearing = true
        AeriUi.enable(clearData, false)
        clearStatus.setText(R.string.aeri_site_clearing_data)
        clearStatus.visibility = View.VISIBLE
        WebsitePermissionsFetcher(siteSettingsDelegate).fetchPreferencesForCategory(category) { websites ->
            if (profile.shutdownStarted()) return@fetchPreferencesForCategory
            val website = SingleWebsiteSettings.mergePermissionAndStorageInfoForTopLevelOrigin(address, websites)
            SiteDataCleaner.clearData(siteSettingsDelegate, website) {
                if (!closed && isCurrent()) {
                    clearing = false
                    clearStatus.setText(R.string.aeri_site_data_cleared)
                    AeriUi.enable(clearData, canClearSiteData())
                    reload.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun showHiddenElements(group: LinearLayout) {
        group.removeAllViews()
        val selectors = elementRules.selectors(site)
        if (selectors.isEmpty()) {
            addRow(group, AeriUi.text(context, 14f, AeriUi.MUTED).apply {
                setText(R.string.aeri_zap_no_rules)
                setPaddingRelative(dp(14), dp(16), dp(14), dp(16))
            })
        }
        for (selector in selectors) {
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(dp(14), 0, dp(4), 0)
                addView(AeriUi.text(context, 14f).apply {
                    text = selector
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(AeriUi.button(context, Icon.DELETE, R.string.aeri_zap_remove_rule) {
                    if (isCurrent()) {
                        elementRules.remove(site, selector)
                        appearanceChanged()
                        showHiddenElements(group)
                    }
                }.apply { contentDescription = context.getString(R.string.aeri_zap_remove_named_rule, selector) },
                    LinearLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET)))
            }
            addRow(group, row)
        }
    }

    private fun section(label: Int): LinearLayout {
        body.addView(AeriUi.text(context, 13f, AeriUi.MUTED).apply {
            setText(label)
            setPaddingRelative(dp(14), dp(18), 0, dp(8))
            isAccessibilityHeading = true
        })
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = AeriUi.surface(context, AeriUi.GROUP, 16)
            clipToOutline = true
            body.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    @SuppressLint("UseKtx") // The Chromium target uses the Java AndroidX Core library.
    private fun addRow(group: LinearLayout, row: View) {
        if (group.childCount > 0) {
            group.addView(View(context).apply {
                setBackgroundColor(AeriUi.color(context, AeriUi.SURFACE))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
        }
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun toggle(
        group: LinearLayout,
        icon: Icon,
        label: Int,
        option: AeriSitePolicy.Option,
        enabled: Boolean = true,
        changed: () -> Unit,
    ) {
        addRow(group, Switch(context).apply {
            setText(label)
            textSize = 15f
            setTextColor(AeriUi.color(context, AeriUi.TEXT))
            setCompoundDrawablesRelativeWithIntrinsicBounds(AeriUi.icon(context, icon), null, null, null)
            compoundDrawablePadding = dp(12)
            background = AeriUi.ripple(context, Color.TRANSPARENT, 0)
            isChecked = policy.enabled(site, option)
            minimumHeight = dp(56)
            setPaddingRelative(dp(12), dp(4), dp(14), dp(4))
            AeriUi.styleSwitch(context, this)
            AeriUi.enable(this, enabled)
            setOnCheckedChangeListener { _, checked ->
                if (isCurrent()) {
                    policy.set(site, option, checked)
                    changed()
                }
            }
        })
    }

    private fun permission(group: LinearLayout, label: Int, type: Int, requiresSecureSite: Boolean = false) {
        val profile = tab.profile
        val geo = type == ContentSettingsType.GEOLOCATION_WITH_OPTIONS
        val geolocation = if (geo) PermissionInfo(type, site.origin, null, false) else null
        val trustworthy = origin.scheme == "https" || origin.host == "localhost" ||
            origin.host == "127.0.0.1" || origin.host == "[::1]"
        val editable = WebsitePreferenceBridge.isContentSettingUserModifiable(profile, type)
        choices(group, ContentSettingsResources.getIcon(type), label, Permission.entries.map(Permission::label), current = {
            if (WebsitePreferenceBridge.isContentSettingGlobal(profile, type, origin, origin)) {
                Permission.DEFAULT.ordinal
            } else {
                val value = geolocation?.getGeolocationSetting(profile)?.mApproximate
                    ?: WebsitePreferenceBridge.getContentSetting(profile, type, origin, origin)
                Permission.entries.firstOrNull { it.setting == value }?.ordinal ?: Permission.DEFAULT.ordinal
            }
        }, available = { index ->
            editable && (index != Permission.ALLOW.ordinal || !requiresSecureSite || trustworthy)
        }) { index ->
            val value = Permission.entries[index].setting
            if (geolocation != null) {
                val old = geolocation.getGeolocationSetting(profile)
                val precise = if (value == ContentSetting.ALLOW && old.mApproximate == ContentSetting.ALLOW) {
                    old.mPrecise
                } else value
                geolocation.setGeolocationSetting(profile,
                    if (value == ContentSetting.DEFAULT) null else GeolocationSetting(value, precise))
            } else {
                WebsitePreferenceBridge.setContentSettingDefaultScope(profile, type, origin, origin, value)
            }
            if (type == ContentSettingsType.COOKIES || type == ContentSettingsType.JAVASCRIPT) {
                reload.visibility = View.VISIBLE
            }
        }
    }

    private fun choices(
        group: LinearLayout,
        icon: Int,
        label: Int,
        options: List<Int>,
        current: () -> Int,
        available: (Int) -> Boolean = { true },
        choose: (Int) -> Unit,
    ) {
        val value = AeriUi.text(context, 13f, AeriUi.MUTED).apply {
            setPaddingRelative(dp(8), 0, dp(4), 0)
        }
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            background = AeriUi.ripple(context, Color.TRANSPARENT, 0)
            setPaddingRelative(dp(12), dp(5), dp(10), dp(5))
            isFocusable = true
            addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(AeriUi.color(context, AeriUi.TEXT))
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
            addView(AeriUi.text(context, 15f).apply { setText(label) },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(value, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(ImageView(context).apply {
                setImageDrawable(AeriUi.icon(context, Icon.FORWARD))
                imageTintList = ColorStateList.valueOf(AeriUi.color(context, AeriUi.MUTED))
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
        }
        fun renderValue() {
            val option = options[current()]
            value.setText(option)
            row.contentDescription = context.getString(R.string.aeri_site_option_label,
                context.getString(label), context.getString(option))
        }
        renderValue()
        AeriUi.enable(row, options.indices.any(available))
        row.setOnClickWithHaptic {
            if (!isCurrent()) return@setOnClickWithHaptic
            menu?.dismiss()
            val list = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = AeriUi.surface(context, AeriUi.GROUP, 16)
                clipToOutline = true
            }
            val scroll = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                addView(list)
            }
            val popup = PopupWindow(scroll, row.width, WRAP_CONTENT, true).apply {
                setBackgroundDrawable(AeriUi.surface(context, AeriUi.GROUP, 16))
                isOutsideTouchable = true
                elevation = dp(9).toFloat()
                inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
                setOnDismissListener { if (menu === this) menu = null }
            }
            val selected = current()
            options.forEachIndexed { index, option ->
                addRow(list, AeriUi.radioButton(context).apply {
                    setText(option)
                    textSize = 15f
                    setTextColor(AeriUi.color(context, AeriUi.TEXT))
                    buttonTintList = ColorStateList.valueOf(AeriUi.color(context, AeriUi.MUTED))
                    background = AeriUi.ripple(context, Color.TRANSPARENT, 0)
                    minimumHeight = dp(AeriUi.TARGET)
                    setPaddingRelative(dp(2), dp(4), dp(12), dp(4))
                    isChecked = index == selected
                    AeriUi.enable(this, available(index))
                    setOnClickWithHaptic {
                        if (isCurrent()) {
                            choose(index)
                            renderValue()
                        }
                        popup.dismiss()
                    }
                })
            }
            menu = popup
            val viewport = Rect()
            row.getWindowVisibleDisplayFrame(viewport)
            val position = IntArray(2)
            row.getLocationOnScreen(position)
            val gap = dp(4)
            val above = position[1] - viewport.top - gap
            val below = viewport.bottom - position[1] - row.height - gap
            list.measure(View.MeasureSpec.makeMeasureSpec(row.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val opensAbove = list.measuredHeight > below && above > below
            popup.height = minOf(list.measuredHeight, if (opensAbove) above else below).coerceAtLeast(1)
            val offset = if (opensAbove) -(row.height + popup.height + gap) else gap
            popup.showAsDropDown(row, 0, offset)
        }
        addRow(group, row)
    }

    private fun dp(value: Int) = AeriUi.dp(context, value)
}

// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import org.chromium.base.supplier.ObservableSuppliers
import org.chromium.chrome.browser.aeri.AeriUi.Icon
import org.chromium.components.browser_ui.widget.gesture.BackPressHandler
import java.util.function.Consumer

/** Aeri's library navigation and search, with Chromium supplying the download list and actions. */
class AeriDownloadScreen(
    private val context: Context,
    list: View,
    close: Runnable?,
    settings: Runnable,
    cancelSelection: Runnable,
    shareSelection: Runnable,
    removeSelection: Runnable,
    search: Consumer<String>,
) : BackPressHandler {
    private val hasQuery = ObservableSuppliers.createNonNull(false)
    private val field = AeriUi.librarySearchField(context, R.string.aeri_search_downloads)
    private val searchBar = AeriUi.librarySearchBar(context, field)
    private val normalTitle = AeriUi.text(context, 16f).apply { setText(R.string.aeri_downloads) }
    private val selectionTitle = AeriUi.text(context, 16f)
    private val normalHeader = AeriUi.libraryHeader(
        context,
        normalTitle,
        close?.let { AeriUi.button(context, Icon.BACK, R.string.aeri_go_back_settings, onClick = it::run) },
        listOf(AeriUi.button(context, Icon.SETTINGS, R.string.aeri_download_settings, onClick = settings::run)),
    )
    private val selectionHeader = AeriUi.libraryHeader(
        context,
        selectionTitle,
        AeriUi.button(context, Icon.BACK, R.string.aeri_cancel_download_selection, onClick = cancelSelection::run),
        listOf(
            AeriUi.button(context, Icon.SHARE, R.string.aeri_share_selected_downloads, onClick = shareSelection::run),
            AeriUi.button(context, Icon.DELETE, R.string.aeri_remove_selected_downloads, onClick = removeSelection::run),
        ),
    ).apply { visibility = View.GONE }

    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isFocusableInTouchMode = true
        setBackgroundColor(AeriUi.color(context, AeriUi.SURFACE))
        addView(normalHeader, AeriUi.libraryHeaderParams(context))
        addView(selectionHeader, AeriUi.libraryHeaderParams(context))
        addView(searchBar, LinearLayout.LayoutParams(MATCH_PARENT, AeriUi.dp(context, 48)).apply {
            marginStart = AeriUi.dp(context, AeriUi.MARGIN)
            marginEnd = AeriUi.dp(context, AeriUi.MARGIN)
            bottomMargin = AeriUi.dp(context, 4)
        })
        addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        requestFocus()
    }

    init {
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty()
                hasQuery.set(query.isNotEmpty())
                search.accept(query)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    fun updateSelection(count: Int) {
        val selecting = count > 0
        if (selecting) {
            selectionTitle.text = context.resources.getQuantityString(R.plurals.aeri_download_selection_count, count, count)
            if (field.hasFocus()) {
                context.getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(field.windowToken, 0)
                view.requestFocus()
            }
        }
        normalHeader.visibility = if (selecting) View.GONE else View.VISIBLE
        selectionHeader.visibility = if (selecting) View.VISIBLE else View.GONE
        searchBar.visibility = if (selecting) View.GONE else View.VISIBLE
    }

    override fun getHandleBackPressChangedSupplier() = hasQuery

    override fun handleBackPress(): Int {
        field.text.clear()
        view.requestFocus()
        return BackPressHandler.BackPressResult.SUCCESS
    }
}

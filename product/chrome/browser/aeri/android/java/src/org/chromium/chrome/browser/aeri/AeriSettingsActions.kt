// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.net.Uri
import org.chromium.base.Callback

interface AeriSettingsActions {
    data class Engine(val keyword: String, val name: String, val selected: Boolean)
    data class Engines(val options: List<Engine>, val managed: Boolean)
    data class Visit(val id: Long, val title: String, val url: String, val time: Long)
    data class ClosedTab(val id: Int, val title: String, val url: String, val pending: Boolean)
    data class Pin(val title: String, val url: String)

    interface RecentlyClosed {
        fun tabs(): List<ClosedTab>
        fun restore(tab: ClosedTab): Boolean
        fun close()
    }

    fun interface HistoryResults {
        fun update(query: String, visits: List<Visit>, more: Boolean)
    }

    fun interface PinsFileResult {
        fun update(uri: Uri?)
    }

    interface History {
        fun search(query: String)
        fun more()
        fun remove(id: Long)
        fun close()
    }

    fun loadEngines(result: Callback<Engines>)
    fun selectEngine(keyword: String)
    fun canDeleteHistory(): Boolean
    fun createHistory(result: HistoryResults): History
    fun createRecentlyClosed(changed: Runnable): RecentlyClosed
    fun clearHistory(done: Runnable)
    fun removePin(url: String): Boolean
    fun renamePin(url: String, title: String): Boolean
    fun importPins(pins: List<Pin>): List<String>?
    fun chooseFile(export: Boolean, backup: Boolean, result: PinsFileResult): Boolean
}

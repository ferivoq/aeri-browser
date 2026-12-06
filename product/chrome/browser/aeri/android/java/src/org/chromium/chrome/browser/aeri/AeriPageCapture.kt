// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.graphics.Bitmap
import android.graphics.Rect

/** A compositor frame and its live viewport in screen coordinates. */
object AeriPageCapture {
    data class Frame(val bitmap: Bitmap, val bounds: Rect)

    fun interface Result {
        fun onCaptured(frame: Frame?)
    }
}

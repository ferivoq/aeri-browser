// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import org.jni_zero.JNINamespace;
import org.jni_zero.JniType;
import org.jni_zero.NativeMethods;

import org.chromium.base.Callback;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.content_public.browser.WebContents;

@JNINamespace("aeri")
@NullMarked
final class AeriAdBlockBridge {
    private AeriAdBlockBridge() {}

    static void load(
            String[] paths, int[] categories, boolean enabled, boolean keepPrevious,
            Callback<Integer> callback) {
        AeriAdBlockBridgeJni.get().load(paths, categories, enabled, keepPrevious, callback);
    }

    static void setSiteOptions(String origin, boolean offTheRecord, int enabled) {
        AeriAdBlockBridgeJni.get().setSiteOptions(origin, offTheRecord, enabled);
    }

    static boolean canReloadWithoutBlocking(WebContents contents) {
        return AeriAdBlockBridgeJni.get().canReloadWithoutBlocking(contents);
    }

    static boolean reloadWithoutBlocking(WebContents contents) {
        return AeriAdBlockBridgeJni.get().reloadWithoutBlocking(contents);
    }

    static boolean isBlockingPaused(WebContents contents) {
        return AeriAdBlockBridgeJni.get().isBlockingPaused(contents);
    }

    static String @Nullable [] takeAdCosmeticUpdate(
            WebContents contents, String pageUrl, boolean enabled) {
        return AeriAdBlockBridgeJni.get().takeAdCosmeticUpdate(contents, pageUrl, enabled);
    }

    @NativeMethods
    interface Natives {
        boolean canReloadWithoutBlocking(WebContents contents);
        boolean reloadWithoutBlocking(WebContents contents);
        boolean isBlockingPaused(WebContents contents);
        String @Nullable [] takeAdCosmeticUpdate(
                WebContents contents, @JniType("std::string") String pageUrl, boolean enabled);
        void load(
                @JniType("std::vector<std::string>") String[] paths,
                @JniType("std::vector<int32_t>") int[] categories,
                boolean enabled,
                boolean keepPrevious,
                Callback<Integer> callback);
        void setSiteOptions(@JniType("std::string") String origin, boolean offTheRecord, int enabled);
    }
}

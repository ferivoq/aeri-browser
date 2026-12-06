// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class AeriAppEntryTest {
    private static Intent webLink() {
        return new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/article"));
    }

    private static Activity browser() {
        var activity = Robolectric.buildActivity(Activity.class).setup().visible().get();
        activity.setContentView(new FrameLayout(activity));
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS);
        // This no-window-manager harness lays out the decor but leaves AttachInfo's window
        // visibility at GONE. Simulate the visible window Android supplies before drawing it.
        Object attached = ReflectionHelpers.getField(activity.getWindow().getDecorView(), "mAttachInfo");
        ReflectionHelpers.setField(attached, "mWindowVisibility", View.VISIBLE);
        return activity;
    }

    @Test
    public void onlyWebViewIntentsUseTheEntrance() {
        assertTrue(AeriAppEntry.isWebLink(webLink()));
        assertTrue(AeriAppEntry.isWebLink(new Intent(Intent.ACTION_VIEW, Uri.parse("http://example.com"))));
        assertFalse(AeriAppEntry.isWebLink(null));
        assertFalse(AeriAppEntry.isWebLink(new Intent(Intent.ACTION_MAIN)));
        assertFalse(AeriAppEntry.isWebLink(new Intent(Intent.ACTION_SEND, Uri.parse("https://example.com"))));
        for (String url : new String[] {"chrome://downloads", "aeri://callback", "file:///tmp/page.html", "https:"}) {
            assertFalse(AeriAppEntry.isWebLink(new Intent(Intent.ACTION_VIEW, Uri.parse(url))));
        }
    }

    @Test
    public void interruptedEntryRestoresOriginalTransformsAndRemovesBackdrop() {
        var activity = browser();
        View content = activity.findViewById(android.R.id.content);
        var decor = (ViewGroup) activity.getWindow().getDecorView();
        int children = decor.getChildCount();
        content.setTranslationX(7f);
        content.setAlpha(0.8f);
        content.setScaleX(0.9f);
        content.setScaleY(0.95f);

        AeriAppEntry.onExternalLink(activity, webLink());
        assertTrue(content.getTranslationX() > 7f);
        assertEquals(children + 1, decor.getChildCount());
        // A second link during the opening must not accumulate offsets or leave a second curtain.
        AeriAppEntry.onExternalLink(activity, webLink());
        assertEquals(children + 1, decor.getChildCount());
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS);
        assertEquals(7f, content.getTranslationX(), 0.001f);
        assertEquals(0.8f, content.getAlpha(), 0.001f);
        assertEquals(0.9f, content.getScaleX(), 0.001f);
        assertEquals(0.95f, content.getScaleY(), 0.001f);
        assertEquals(children, decor.getChildCount());
    }

    @Test
    public void hiddenTaskKeepsItsEntranceForTheFirstVisibleDraw() {
        var activity = browser();
        View content = activity.findViewById(android.R.id.content);
        var decor = activity.getWindow().getDecorView();
        decor.setVisibility(View.INVISIBLE);
        AeriAppEntry.onExternalLink(activity, webLink());
        assertTrue(content.getTranslationX() > 0f);
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS);
        assertTrue(content.getTranslationX() > 0f);
        decor.setVisibility(View.VISIBLE);
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS);
        assertEquals(0f, content.getTranslationX(), 0.001f);
        assertEquals(1f, content.getAlpha(), 0.001f);
    }

    @Test
    public void reducedMotionLeavesTheBrowserImmediatelyUsable() {
        var activity = browser();
        View content = activity.findViewById(android.R.id.content);
        var decor = (ViewGroup) activity.getWindow().getDecorView();
        int children = decor.getChildCount();
        ValueAnimator.setDurationScale(0f);
        try {
            AeriAppEntry.onExternalLink(activity, webLink());
            assertEquals(0f, content.getTranslationX(), 0f);
            assertEquals(1f, content.getAlpha(), 0f);
            assertEquals(children, decor.getChildCount());
        } finally {
            ValueAnimator.setDurationScale(1f);
        }
    }
}

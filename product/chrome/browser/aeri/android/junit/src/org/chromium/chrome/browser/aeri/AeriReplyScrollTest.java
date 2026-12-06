// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import kotlin.Unit;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class AeriReplyScrollTest {
    @Test
    public void followsReplyBeforeFooterAndRespectsReadingPosition() {
        var activity = Robolectric.buildActivity(Activity.class).setup().get();
        var column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(0, 0, 0, 64);
        var reply = new View(activity);
        column.addView(reply, new LinearLayout.LayoutParams(320, 600));
        column.addView(new View(activity), new LinearLayout.LayoutParams(320, 400));
        var scroll = new ReplyScrollView(activity, column, true, following -> Unit.INSTANCE);
        var screen = new FrameLayout(activity);
        screen.addView(scroll, new FrameLayout.LayoutParams(320, 240));
        activity.setContentView(screen);
        settle();
        assertEquals(240, scroll.getHeight());

        scroll.follow(reply);
        settle();
        int firstEnd = scroll.getScrollY();
        assertEquals(440, firstEnd);

        touchScroll(scroll, 100);
        reply.setLayoutParams(new LinearLayout.LayoutParams(320, 800));
        scroll.follow(reply);
        settle();
        assertEquals(100, scroll.getScrollY());

        scroll.scrollTo(0, firstEnd + 200);
        reply.setLayoutParams(new LinearLayout.LayoutParams(320, 960));
        scroll.follow(reply);
        settle();
        assertEquals(firstEnd + 360, scroll.getScrollY());
    }

    @Test
    public void keyboardReflowDoesNotPauseFollowingAndNewSendRestartsIt() {
        var activity = Robolectric.buildActivity(Activity.class).setup().get();
        var column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        var oldAnswer = new View(activity);
        column.addView(oldAnswer, new LinearLayout.LayoutParams(320, 1000));
        var question = new View(activity);
        column.addView(question, new LinearLayout.LayoutParams(320, 80));
        var waiting = new View(activity);
        column.addView(waiting, new LinearLayout.LayoutParams(320, 48));
        var scroll = new ReplyScrollView(activity, column, true, following -> Unit.INSTANCE);
        var screen = new FrameLayout(activity);
        screen.addView(scroll, new FrameLayout.LayoutParams(320, 240));
        activity.setContentView(screen);
        settle();

        scroll.follow(oldAnswer);
        settle();
        touchScroll(scroll, 100);
        scroll.beginReply();
        scroll.follow(waiting);
        settle();
        assertTrue(scroll.getScrollY() >= 880);

        // Focus restoration or closing the keyboard can move the viewport without a reading gesture.
        scroll.scrollTo(0, 150);
        waiting.setLayoutParams(new LinearLayout.LayoutParams(320, 600));
        scroll.follow(waiting);
        settle();
        assertTrue(scroll.getScrollY() >= 1440);

        touchScroll(scroll, 200);
        waiting.setLayoutParams(new LinearLayout.LayoutParams(320, 800));
        scroll.follow(waiting);
        settle();
        assertEquals(200, scroll.getScrollY());
        scroll.beginReply();
        scroll.follow(waiting);
        settle();
        assertTrue(scroll.getScrollY() >= 1640);
    }

    private static void touchScroll(ReplyScrollView scroll, int y) {
        long time = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 150, 100, 0);
        scroll.dispatchTouchEvent(down);
        down.recycle();
        scroll.scrollTo(0, y);
        MotionEvent up = MotionEvent.obtain(time, time, MotionEvent.ACTION_CANCEL, 150, 100, 0);
        scroll.dispatchTouchEvent(up);
        up.recycle();
    }

    private static void settle() {
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS);
    }
}

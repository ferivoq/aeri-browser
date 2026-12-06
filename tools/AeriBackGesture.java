// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

public final class AeriBackGesture {
    public static void main(String[] args) throws Exception {
        var manager = Class.forName("android.hardware.input.InputManagerGlobal");
        var input = manager.getMethod("getInstance").invoke(null);
        var inject = manager.getMethod("injectInputEvent", InputEvent.class, int.class);
        float y = Float.parseFloat(args[0]);
        float travel = Float.parseFloat(args[1]);
        long down = SystemClock.uptimeMillis();
        for (int step = 0; step <= 15; ++step) {
            int action = step == 0 ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_MOVE;
            send(inject, input, down, action, 1 + travel * step / 15, y);
            SystemClock.sleep(20);
        }
        SystemClock.sleep(180);
        send(inject, input, down, MotionEvent.ACTION_CANCEL, 1 + travel, y);
    }

    private static void send(java.lang.reflect.Method inject, Object input, long down, int action,
            float x, float y) throws Exception {
        var event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            if (!Boolean.TRUE.equals(inject.invoke(input, event, 2))) {
                throw new IllegalStateException("Android rejected the test gesture");
            }
        } finally {
            event.recycle();
        }
    }
}

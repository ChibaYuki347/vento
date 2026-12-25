// SPDX-FileCopyrightText: 2026 ChibaYuki347
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

/**
 * A touch-sensitive keyboard (the Unihertz Titan 2 Elite's) as a touchpad.
 *
 * <p>The keys and the surface over them are two devices, and the second reports
 * absolute finger positions as {@code SOURCE_TOUCHPAD}: neither a touch on the
 * screen nor a mouse, so nothing else here takes it. It gets a gesture layer of
 * its own, so a swipe, a tap and two fingers mean what they do on the screen,
 * but never reach the widgets drawn there.
 *
 * <p>Typing touches the surface too. A key going down therefore ends whatever
 * gesture the finger pressing it had begun, before its lift can become a click,
 * and a touch that lands within {@link #TYPING_MS} of a key is the next letter
 * rather than a gesture.
 */
public final class KeySurface {

    static final long TYPING_MS = 300;

    private static final int SOURCE_TOUCHPAD = 0x00100008;

    private final GestureRecognizer gestures;
    private final TouchRouter router;
    private long lastKey = Long.MIN_VALUE / 2;
    private boolean ignoring;            // until every finger has lifted

    public KeySurface(GestureRecognizer gestures) {
        this.gestures = gestures;
        this.router = new TouchRouter(gestures);
    }

    /** By device as well as source: the phone passes the touches on under others too. */
    public static boolean isSurface(MotionEvent ev) {
        return (ev.getSource() & SOURCE_TOUCHPAD) == SOURCE_TOUCHPAD || isDevice(ev.getDevice());
    }

    /**
     * An arrow key the phone made up from a swipe, for apps that do not take
     * the swipe itself. This one does, so it is to be dropped.
     */
    public static boolean isSwipeKey(KeyEvent ev) {
        return isDevice(ev.getDevice());
    }

    private static boolean isDevice(InputDevice device) {
        return device != null && "touchPad".equals(device.getName());
    }

    public boolean onMotionEvent(MotionEvent ev) {
        if (!isSurface(ev)) {
            return false;
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                Log.i("KeySurface", "down " + ev.getX() + "," + ev.getY()
                        + " source " + Integer.toHexString(ev.getSource()));
                if (began(ev.getEventTime())) {
                    router.onTouchEvent(ev);
                }
            }
            case MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE,
                 MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP,
                 MotionEvent.ACTION_CANCEL -> {
                if (!ignoring) {
                    router.onTouchEvent(ev);
                }
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    /** The same, without Android. */
    void handle(TouchFrame f) {
        final boolean first = f.action == TouchFrame.Action.DOWN && f.count == 1;
        if (first ? began(f.time) : !ignoring) {
            router.handle(f);
        }
    }

    private boolean began(long t) {
        ignoring = t - lastKey < TYPING_MS;
        return !ignoring;
    }

    /** A key on the keyboard under the surface went down or came up. */
    public void keyPressed(long t) {
        lastKey = t;
        if (!ignoring) {
            ignoring = true;
            cancel(t);
        }
    }

    /** Let go of everything, as {@link TouchRouter#cancel}. */
    public void cancel(long t) {
        router.cancel(t);
        gestures.cancelAll(t);
    }

    public void setRelative(boolean relative) {
        gestures.setRelative(relative);
    }
}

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
 * <p>The surface may only ever report one finger, so its right edge stands in
 * for the second: a swipe that starts there scrolls, and a tap there is a right
 * click. The recognizer is simply shown two fingers moving together.
 *
 * <p>A finger held still for {@link #LONG_PRESS_MS} and then moved drags, to
 * select text; not just after a key, when it is a thumb resting between letters.
 *
 * <p>Typing touches the surface too. A key going down therefore ends whatever
 * gesture the finger pressing it had begun, before its lift can become a click,
 * and a touch that lands within {@link #TYPING_MS} of a key is the next letter
 * rather than a gesture.
 */
public final class KeySurface {

    static final long TYPING_MS = 300;
    private static final long LOOSE_TAP_MS = 180;
    public static final long LONG_PRESS_MS = 400;
    static final long RESTING_MS = 1000;
    /** Where the right edge begins: about one key's width. */
    static final float EDGE = 0.88f;
    private static final float PHANTOM_PX = 200;

    // An edge scroll let go of while moving carries on, slowing by e every
    // GLIDE_TAU_MS: the keyboard is too short to scroll a page in one swipe.
    private static final long GLIDE_TICK_MS = 16;
    private static final float GLIDE_TAU_MS = 325;
    private static final float GLIDE_MIN = 0.3f, GLIDE_MAX = 5, GLIDE_STOP = 0.05f; // px/ms
    private static final long GLIDE_WINDOW_MS = 60;

    private static final int SOURCE_TOUCHPAD = 0x00100008;

    private final GestureRecognizer gestures;
    private final TouchRouter router;
    private final Scheduler scheduler;
    private final Runnable glideTick = this::glide;
    private float glideSpeed;            // px/ms, down positive; 0 when not gliding
    private final float[] trailY = new float[8];
    private final long[] trailT = new long[8];
    private int trail;                   // how many there have been
    private long lastKey = Long.MIN_VALUE / 2;
    private final Runnable longPressed;
    private boolean ignoring;            // until every finger has lifted
    private boolean edge;                // this gesture began on the right edge
    private float edgeX;                 // where: it scrolls up and down only
    private float width = 1079;
    private final TouchFrame in = new TouchFrame(), out = new TouchFrame();

    // For the log alone.
    private long downTime;
    private float downX, downY, strayed;
    private int fingers;

    /** @param longPressed run once a finger held still may drag, or {@code null} */
    public KeySurface(GestureRecognizer gestures, Scheduler scheduler, Runnable longPressed) {
        this.longPressed = longPressed;
        this.gestures = gestures;
        this.scheduler = scheduler;
        this.router = new TouchRouter(gestures);
        gestures.setLooseTapMs(LOOSE_TAP_MS);
    }

    /** By device as well as source: the phone passes the touches on under others too. */
    public static boolean isSurface(MotionEvent ev) {
        return (ev.getSource() & SOURCE_TOUCHPAD) == SOURCE_TOUCHPAD || isDevice(ev.getDevice());
    }

    /**
     * Takes the keys the phone makes up from the surface for apps that do not
     * know of it. The arrows are for swipes, which arrive here as themselves,
     * and are dropped; a confirm key is a tap.
     */
    public boolean onKeyEvent(KeyEvent ev) {
        if (!isDevice(ev.getDevice())) {
            return false;
        }
        if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) {
            Log.i("KeySurface", KeyEvent.keyCodeToString(ev.getKeyCode()));
            if (ev.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER
                    || ev.getKeyCode() == KeyEvent.KEYCODE_ENTER) {
                click(Button.LEFT);
            }
        }
        return true;
    }

    /** Click where the cursor is. */
    public void click(Button button) {
        gestures.tap(button);
    }

    private static boolean isDevice(InputDevice device) {
        return device != null && "touchPad".equals(device.getName());
    }

    public boolean onMotionEvent(MotionEvent ev) {
        if (!isSurface(ev)) {
            return false;
        }
        final TouchFrame.Action action = switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> TouchFrame.Action.DOWN;
            case MotionEvent.ACTION_MOVE -> TouchFrame.Action.MOVE;
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> TouchFrame.Action.UP;
            case MotionEvent.ACTION_CANCEL -> TouchFrame.Action.CANCEL;
            default -> null;
        };
        if (action == null) {
            return false;
        }
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && ev.getDevice() != null) {
            final InputDevice.MotionRange range = ev.getDevice().getMotionRange(MotionEvent.AXIS_X);
            if (range != null && range.getMax() > 0) {
                width = range.getMax();
            }
        }
        in.set(action, ev.getActionIndex(), ev.getEventTime());
        for (int i = 0; i < ev.getPointerCount(); i++) {
            in.add(ev.getPointerId(i), ev.getX(i), ev.getY(i));
        }
        handle(in);
        log(ev);
        return true;
    }

    /** One line a touch: whether it was taken, and what a tap was measured by. */
    private void log(MotionEvent ev) {
        final float x = ev.getX(), y = ev.getY();
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            downTime = ev.getEventTime();
            downX = x;
            downY = y;
            strayed = 0;
            fingers = 0;
        }
        strayed = Math.max(strayed, Math.max(Math.abs(x - downX), Math.abs(y - downY)));
        fingers = Math.max(fingers, ev.getPointerCount());
        if (ev.getActionMasked() == MotionEvent.ACTION_UP
                || ev.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            Log.i("KeySurface", MotionEvent.actionToString(ev.getAction()) + " from "
                    + downX + "," + downY + " " + (ev.getEventTime() - downTime) + "ms strayed "
                    + strayed + " fingers " + fingers + (edge ? " edge" : "")
                    + (ignoring ? " IGNORED" : ""));
        }
    }

    /** {@link #onMotionEvent} without Android. */
    void handle(TouchFrame f) {
        final boolean first = f.action == TouchFrame.Action.DOWN && f.count == 1;
        if (first) {
            edge = f.x[0] > width * EDGE;
            edgeX = f.x[0];
            trail = 0;
            stopGlide();
        }
        if (first ? !began(f.time) : ignoring) {
            return;
        }
        if (!edge || f.action == TouchFrame.Action.CANCEL) {
            router.handle(f);
        } else if (f.count > 1) {
            // A real second finger, so there is no need of the pretend one.
            ignoring = true;
            cancel(f.time);
        } else {
            switch (f.action) {
                case DOWN -> {
                    router.handle(f);
                    router.handle(pair(f, 1));
                }
                case MOVE -> {
                    router.handle(pair(f, 0));
                    trailY[trail % trailY.length] = f.y[0];
                    trailT[trail++ % trailT.length] = f.time;
                }
                case UP -> {
                    router.handle(pair(f, 1));
                    router.handle(f);
                    startGlide(f.time);
                }
                default -> { }
            }
        }
    }

    private void startGlide(long t) {
        // Between the newest sample and the oldest still in the window.
        final int kept = Math.min(trail, trailT.length);
        if (kept < 2) {
            return;
        }
        final int last = (trail - 1) % trailT.length;
        if (t - trailT[last] > GLIDE_WINDOW_MS) {
            return; // it had stopped first
        }
        int first = last;
        for (int i = 2; i <= kept; i++) {
            final int k = (trail - i) % trailT.length;
            if (t - trailT[k] > GLIDE_WINDOW_MS) {
                break;
            }
            first = k;
        }
        final long span = trailT[last] - trailT[first];
        if (span <= 0) {
            return;
        }
        final float v = (trailY[last] - trailY[first]) / span;
        if (Math.abs(v) >= GLIDE_MIN) {
            glideSpeed = Math.max(-GLIDE_MAX, Math.min(GLIDE_MAX, v));
            scheduler.postDelayed(glideTick, GLIDE_TICK_MS);
        }
    }

    private void glide() {
        gestures.scroll(0, glideSpeed * GLIDE_TICK_MS);
        glideSpeed *= (float) Math.exp(-GLIDE_TICK_MS / GLIDE_TAU_MS);
        if (Math.abs(glideSpeed) > GLIDE_STOP) {
            scheduler.postDelayed(glideTick, GLIDE_TICK_MS);
        } else {
            glideSpeed = 0;
        }
    }

    private void stopGlide() {
        glideSpeed = 0;
        scheduler.removeCallbacks(glideTick);
    }

    /** See {@link GestureRecognizer#setWheelScale}. */
    public void setWheelScale(float scale) {
        gestures.setWheelScale(scale);
    }

    private TouchFrame pair(TouchFrame f, int index) {
        return out.set(f.action, index, f.time)
                .add(f.id[0], edgeX, f.y[0])
                .add(f.id[0] + 1, edgeX - PHANTOM_PX, f.y[0]);
    }

    private boolean began(long t) {
        ignoring = t - lastKey < TYPING_MS;
        gestures.setLongPress(t - lastKey < RESTING_MS ? 0 : LONG_PRESS_MS, longPressed);
        return !ignoring;
    }

    /** A key on the keyboard under the surface went down or came up. */
    public void keyPressed(long t) {
        lastKey = t;
        stopGlide();
        if (!ignoring) {
            ignoring = true;
            cancel(t);
        }
    }

    /** Let go of everything, as {@link TouchRouter#cancel}. */
    public void cancel(long t) {
        stopGlide();
        router.cancel(t);
        gestures.cancelAll(t);
    }

    public void setRelative(boolean relative) {
        gestures.setRelative(relative);
    }
}

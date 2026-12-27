// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

/**
 * A round button over the desktop that clicks where the pointer is, not where
 * the finger is.
 *
 * <p>For what a finger cannot touch: something behind the camera, in a rounded
 * corner, or smaller than a fingertip. It is a small touchpad: a finger that
 * starts on it moves the pointer by as much as it travels, however far off the
 * button it goes, and a tap clicks, so one thumb does both. A
 * {@link GestureRecognizer} of its own does that, and with it the double click
 * and the drag after a tap.
 *
 * <p>A finger held still has hold of the button itself: it moves the button if
 * it then travels, and right-clicks if it lifts where it was.
 *
 * <p>A model, like {@link Toolbar}: it draws nothing.
 */
public final class ClickButton implements TouchRouter.Claim {

    /** How long a finger is held still to have hold of the button. */
    public static final long LONG_PRESS_MS = 400;

    public interface Listener {
        void clickButtonChanged();

        /** It clicked, for the feedback a button under glass does not give. */
        void clickButtonClicked(Button button);

        /** A finger held still may now move it. */
        void clickButtonHeld();

        /** It was moved and let go of, at these fractions of the room it has. */
        void clickButtonMoved(float x, float y);
    }

    private static final int NONE = Integer.MIN_VALUE;

    private final Config cfg;
    private final GestureRecognizer pad;
    private final Scheduler handler;
    private final Runnable longPress = this::heldStill;
    private Listener listener;

    private int viewW, viewH;
    private float insetTop, insetBottom;
    private boolean visible;
    private float fx = 0.95f, fy = 0.6f;

    private int activeId = NONE;
    private boolean held, dragging; // has hold of the button, and has moved it
    private float pressX, pressY, lastX, lastY, pressLeft, pressTop;
    private long spare; // extra fingers: kept from the touchpad behind, then ignored

    /** @param sink a button source of its own ({@code CursorController.newButtonSource}) */
    public ClickButton(Config cfg, MouseSink sink, Scheduler handler) {
        this.cfg = cfg;
        // No view size, so it is a surface to move on and not places to touch.
        this.pad = new GestureRecognizer(cfg, sink, null, handler);
        this.handler = handler;
    }

    public void setListener(Listener l) {
        listener = l;
    }

    /** @see GestureRecognizer#setRelative */
    public void setRelative(boolean relative) {
        pad.setRelative(relative);
    }

    public void setViewSize(int w, int h) {
        viewW = w;
        viewH = h;
        changed();
    }

    /** What it may not sit in, at the top and the bottom of the window. */
    public void setInsets(float top, float bottom) {
        if (top == insetTop && bottom == insetBottom) {
            return;
        }
        insetTop = top;
        insetBottom = bottom;
        changed();
    }

    public boolean visible() {
        return visible;
    }

    public void setVisible(boolean v) {
        if (visible == v) {
            return;
        }
        visible = v;
        claimCancelled(0);
        changed();
    }

    /** Where it sits, as fractions of the room it has. */
    public void setPosition(float x, float y) {
        fx = clamp(x);
        fy = clamp(y);
        changed();
    }

    // ---- what the view draws ----------------------------------------------

    public float size() {
        return cfg.clickButtonPx;
    }

    public float left() {
        return fx * roomX();
    }

    public float top() {
        return insetTop + fy * roomY();
    }

    public float centreX() {
        return left() + size() / 2;
    }

    public float centreY() {
        return top() + size() / 2;
    }

    /** A finger is using it as a touchpad. */
    public boolean pressed() {
        return activeId != NONE && !held;
    }

    /** A finger has hold of the button itself. */
    public boolean held() {
        return held;
    }

    private float roomX() {
        return Math.max(0, viewW - size());
    }

    private float roomY() {
        return Math.max(0, viewH - insetTop - insetBottom - size());
    }

    // ---- TouchRouter.Claim -------------------------------------------------

    @Override
    public boolean claimTouch(int id, float x, float y, long t) {
        if (!visible || viewW <= 0 || viewH <= 0
                || Math.hypot(x - centreX(), y - centreY()) > size() / 2) {
            return false;
        }
        if (activeId != NONE) {
            spare |= bit(id);
            return true;
        }
        activeId = id;
        pressX = lastX = x;
        pressY = lastY = y;
        pressLeft = left();
        pressTop = top();
        pad.touchBegan(id, x, y, t);
        if (pad.heldButton() == null) { // or it is the second tap of a drag
            handler.postDelayed(longPress, LONG_PRESS_MS);
        }
        changed();
        return true;
    }

    @Override
    public void claimMoved(int id, float x, float y, long t) {
        if (id != activeId) {
            return;
        }
        final float fromX = lastX, fromY = lastY;
        lastX = x;
        lastY = y;
        if (!held) {
            pad.touchMoved(id, fromX, fromY, x, y, t);
            return;
        }
        if (Math.hypot(x - pressX, y - pressY) > cfg.toolbarDragSlopPx) {
            dragging = true;
        }
        if (dragging) {
            final float rx = roomX(), ry = roomY();
            fx = rx <= 0 ? 0 : clamp((pressLeft + x - pressX) / rx);
            fy = ry <= 0 ? 0 : clamp((pressTop + y - pressY - insetTop) / ry);
            changed();
        }
    }

    @Override
    public void claimEnded(int id, float x, float y, long t) {
        if ((spare & bit(id)) != 0) {
            spare &= ~bit(id);
            return;
        }
        if (id != activeId) {
            return;
        }
        final boolean wasHeld = held, moved = dragging || pad.moving();
        if (!wasHeld) {
            pad.touchEnded(id, lastX, lastY, x, y, t);
        }
        release();
        if (wasHeld && moved) {
            if (listener != null) {
                listener.clickButtonMoved(fx, fy);
            }
        } else if (!moved) {
            if (wasHeld) {
                pad.tap(Button.RIGHT);
            }
            if (listener != null) {
                listener.clickButtonClicked(wasHeld ? Button.RIGHT : Button.LEFT);
            }
        }
        changed();
    }

    @Override
    public void claimCancelled(long t) {
        pad.cancelAll(t); // and the button a tap is still holding
        release();
        changed();
    }

    private void heldStill() {
        // A finger creeping along is placing the pointer.
        if (pad.moving() || Math.hypot(lastX - pressX, lastY - pressY) > cfg.moveThresholdPx / 3) {
            return;
        }
        pad.touchCancelled(0); // so that lifting is not a tap
        held = true;
        pressX = lastX;
        pressY = lastY;
        if (listener != null) {
            listener.clickButtonHeld();
        }
        changed();
    }

    private void release() {
        handler.removeCallbacks(longPress);
        activeId = NONE;
        held = false;
        dragging = false;
        spare = 0;
    }

    private void changed() {
        if (listener != null) {
            listener.clickButtonChanged();
        }
    }

    private static long bit(int id) {
        return id >= 0 && id < 64 ? 1L << id : 0;
    }

    private static float clamp(float v) {
        return Math.max(0, Math.min(1, v));
    }
}

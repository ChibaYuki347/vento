// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

/**
 * A round button over the desktop that clicks where the pointer is, not where
 * the finger is.
 *
 * <p>For what a finger cannot touch: something behind the camera, in a rounded
 * corner, or smaller than a fingertip. The pointer is brought to it by dragging
 * anywhere else, and this is pressed wherever it was put.
 *
 * <p>A tap clicks, a finger held still right-clicks, and one that travels moves
 * the button. The click is sent whole when the finger lifts, so moving the
 * button cannot drag anything at the far end, and two taps are a double click.
 *
 * <p>A model, like {@link Toolbar}: it draws nothing.
 */
public final class ClickButton implements TouchRouter.Claim {

    /** How long a finger is held still for a right click. */
    public static final long LONG_PRESS_MS = 400;

    public interface Listener {
        void clickButtonChanged();

        /** It clicked, for the feedback a button under glass does not give. */
        void clickButtonClicked(Button button);

        /** It was moved and let go of, at these fractions of the room it has. */
        void clickButtonMoved(float x, float y);
    }

    private static final int NONE = Integer.MIN_VALUE;

    private final Config cfg;
    private final MouseSink sink;
    private final Scheduler handler;
    private final Runnable longPress = this::heldStill;
    private Listener listener;

    private int viewW, viewH;
    private float insetTop, insetBottom;
    private boolean visible;
    private float fx = 0.95f, fy = 0.6f;

    private int activeId = NONE;
    private boolean dragging, clicked;
    private float pressX, pressY, pressLeft, pressTop;
    private long spare; // extra fingers: kept from the touchpad behind, then ignored

    /** @param sink a button source of its own ({@code CursorController.newButtonSource}) */
    public ClickButton(Config cfg, MouseSink sink, Scheduler handler) {
        this.cfg = cfg;
        this.sink = sink;
        this.handler = handler;
    }

    public void setListener(Listener l) {
        listener = l;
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
        release();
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

    /** A finger is on it and has not started to move it. */
    public boolean pressed() {
        return activeId != NONE && !dragging;
    }

    public boolean dragging() {
        return dragging;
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
        dragging = false;
        clicked = false;
        pressX = x;
        pressY = y;
        pressLeft = left();
        pressTop = top();
        handler.postDelayed(longPress, LONG_PRESS_MS);
        changed();
        return true;
    }

    @Override
    public void claimMoved(int id, float x, float y, long t) {
        if (id != activeId || clicked) {
            return;
        }
        if (!dragging && Math.hypot(x - pressX, y - pressY) > cfg.toolbarDragSlopPx) {
            dragging = true;
            handler.removeCallbacks(longPress);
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
        final boolean moved = dragging, done = clicked;
        release();
        if (moved) {
            if (listener != null) {
                listener.clickButtonMoved(fx, fy);
            }
        } else if (!done) {
            click(Button.LEFT);
        }
        changed();
    }

    @Override
    public void claimCancelled(long t) {
        release();
        changed();
    }

    private void heldStill() {
        clicked = true;
        click(Button.RIGHT);
    }

    private void click(Button button) {
        sink.mouseDown(button.mask());
        sink.mouseUp(button.mask());
        if (listener != null) {
            listener.clickButtonClicked(button);
        }
    }

    private void release() {
        handler.removeCallbacks(longPress);
        activeId = NONE;
        dragging = false;
        clicked = false;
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

// SPDX-FileCopyrightText: 2026 ChibaYuki347
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.pgaskin.remotedesktop.control.harness.Harness;

import org.junit.Test;

import java.util.List;

/** The touch-sensitive keyboard, and above all that typing on it is not pointing. */
public class KeySurfaceTest {

    private int longPresses;
    private final Harness h = Harness.improved();
    private final KeySurface surface =
            new KeySurface(new GestureRecognizer(h.cfg, h, h, h.clock), h.clock, () -> longPresses++);

    private void frame(TouchFrame.Action a, float x, float y) {
        surface.handle(new TouchFrame().set(a, 0, h.clock.now()).add(0, x, y));
    }

    private void swipe() {
        frame(TouchFrame.Action.DOWN, 200, 300);
        for (int i = 1; i <= 20; i++) {
            h.clock.advance(10);
            frame(TouchFrame.Action.MOVE, 200 + 20 * i, 300);
        }
        frame(TouchFrame.Action.UP, 600, 300);
    }

    private void tap() {
        frame(TouchFrame.Action.DOWN, 500, 200);
        h.clock.advance(60);
        frame(TouchFrame.Action.UP, 500, 200);
        h.clock.advance(1000);
    }

    @Test
    public void aSwipeMovesTheCursor() {
        swipe();
        assertTrue(h.mouse.toString(), h.mouse.stream().anyMatch(s -> s.startsWith("move")));
        assertFalse(h.mouse.toString(), h.mouse.stream().anyMatch(s -> s.startsWith("down")));
    }

    @Test
    public void aTapClicks() {
        tap();
        assertEquals(List.of("down LEFT", "up LEFT"), h.mouse);
    }

    @Test
    public void theFingerPressingAKeyDoesNotClick() {
        frame(TouchFrame.Action.DOWN, 500, 200);
        h.clock.advance(20);
        surface.keyPressed(h.clock.now());
        h.clock.advance(60);
        surface.keyPressed(h.clock.now());
        frame(TouchFrame.Action.MOVE, 540, 230);
        frame(TouchFrame.Action.UP, 540, 230);
        h.clock.advance(1000);
        assertEquals(List.of(), h.mouse);
    }

    @Test
    public void aTouchJustAfterAKeyIsTyping() {
        surface.keyPressed(h.clock.now());
        h.clock.advance(KeySurface.TYPING_MS - 1);
        swipe();
        assertEquals(List.of(), h.mouse);
        h.clock.advance(KeySurface.TYPING_MS);
        tap();
        assertEquals(List.of("down LEFT", "up LEFT"), h.mouse);
    }

    @Test
    public void aThumbThatRollsStillTaps() {
        final float stray = h.cfg.moveThresholdPx * 1.6f;
        frame(TouchFrame.Action.DOWN, 500, 200);
        h.clock.advance(60);
        frame(TouchFrame.Action.MOVE, 500 + stray, 200);
        h.clock.advance(40);
        frame(TouchFrame.Action.UP, 500 + stray, 200);
        h.clock.advance(1000);
        assertEquals(List.of("down LEFT", "up LEFT"), h.mouse);
    }

    @Test
    public void aSlowSmallMovementStillMovesTheCursor() {
        frame(TouchFrame.Action.DOWN, 500, 200);
        for (int i = 1; i <= 20; i++) {
            h.clock.advance(20);
            frame(TouchFrame.Action.MOVE, 500 + 2.5f * i, 200);
        }
        frame(TouchFrame.Action.UP, 550, 200);
        h.clock.advance(1000);
        assertTrue(h.mouse.toString(), h.mouse.stream().anyMatch(s -> s.startsWith("move")));
        assertFalse(h.mouse.toString(), h.mouse.stream().anyMatch(s -> s.startsWith("down")));
    }

    @Test
    public void aSwipeOnTheRightEdgeScrolls() {
        frame(TouchFrame.Action.DOWN, 1040, 100);
        for (int i = 1; i <= 20; i++) {
            h.clock.advance(10);
            frame(TouchFrame.Action.MOVE, 1040, 100 + 20 * i);
        }
        frame(TouchFrame.Action.UP, 1040, 500);
        h.clock.advance(1000);
        assertFalse(h.mouse.isEmpty());
        assertTrue(h.mouse.toString(), h.mouse.stream().noneMatch(
                s -> s.startsWith("move") || s.contains("LEFT") || s.contains("RIGHT")));
        assertEquals(List.of(), h.zoom.stream().filter(s -> s.contains("changed")).toList());
    }

    @Test
    public void aTapOnTheRightEdgeIsARightClick() {
        frame(TouchFrame.Action.DOWN, 1040, 200);
        h.clock.advance(60);
        frame(TouchFrame.Action.UP, 1040, 200);
        h.clock.advance(1000);
        assertEquals(List.of("down RIGHT", "up RIGHT"), h.mouse);
    }

    @Test
    public void twoQuickClicksAreTwoClicks() {
        surface.click(Button.LEFT);
        h.clock.advance(100);
        surface.click(Button.LEFT);
        h.clock.advance(1000);
        assertEquals(List.of("down LEFT", "up LEFT", "down LEFT", "up LEFT"), h.mouse);
    }

    private void drag(float dx, int steps) {
        for (int i = 1; i <= steps; i++) {
            h.clock.advance(10);
            frame(TouchFrame.Action.MOVE, 500 + dx * i, 200);
        }
        frame(TouchFrame.Action.UP, 500 + dx * steps, 200);
        h.clock.advance(1000);
    }

    @Test
    public void holdingStillThenMovingDrags() {
        frame(TouchFrame.Action.DOWN, 500, 200);
        h.clock.advance(KeySurface.LONG_PRESS_MS);
        assertEquals(1, longPresses);
        assertEquals("nothing is pressed until it moves", List.of(), h.mouse);
        drag(15, 10);
        assertEquals(h.mouse.toString(), "down LEFT", h.mouse.get(0));
        assertEquals(List.of("down LEFT", "up LEFT"), h.buttonEvents());
        final int up = h.mouse.indexOf("up LEFT");
        assertTrue(h.mouse.toString(), h.mouse.subList(1, up).stream().anyMatch(s -> s.startsWith("move")));
        h.clock.advance(5000);
        assertEquals(0, h.clock.pending());
    }

    @Test
    public void aSwipeThatPausesDoesNotDrag() {
        frame(TouchFrame.Action.DOWN, 500, 200);
        h.clock.advance(50);
        frame(TouchFrame.Action.MOVE, 600, 200);
        h.clock.advance(2 * KeySurface.LONG_PRESS_MS);
        frame(TouchFrame.Action.MOVE, 700, 200);
        frame(TouchFrame.Action.UP, 700, 200);
        h.clock.advance(1000);
        assertEquals(0, longPresses);
        assertEquals(List.of(), h.buttonEvents());
    }

    @Test
    public void aFingerCreepingAlongDoesNotDrag() {
        frame(TouchFrame.Action.DOWN, 500, 200);
        drag(0.6f, 100);
        assertEquals(0, longPresses);
        assertEquals(List.of(), h.buttonEvents());
    }

    @Test
    public void aThumbRestingBetweenLettersDoesNotDrag() {
        surface.keyPressed(h.clock.now());
        h.clock.advance(KeySurface.TYPING_MS + 10);
        frame(TouchFrame.Action.DOWN, 500, 200);
        h.clock.advance(KeySurface.LONG_PRESS_MS);
        drag(15, 10);
        assertEquals(0, longPresses);
        assertEquals(List.of(), h.buttonEvents());
    }

    @Test
    public void aKeyEndsADrag() {
        frame(TouchFrame.Action.DOWN, 500, 200);
        h.clock.advance(KeySurface.LONG_PRESS_MS);
        h.clock.advance(10);
        frame(TouchFrame.Action.MOVE, 560, 200);
        assertEquals(List.of("down LEFT"), h.buttonEvents());
        surface.keyPressed(h.clock.now());
        assertEquals(List.of("down LEFT", "up LEFT"), h.buttonEvents());
    }

    /** With no screen to be at the border of, the cursor used to run off down and right. */
    @Test
    public void aTapThenDragGoesOnlyWhereTheFingerDoes() {
        frame(TouchFrame.Action.DOWN, 500, 200);
        h.clock.advance(60);
        frame(TouchFrame.Action.UP, 500, 200);
        h.clock.advance(100);
        frame(TouchFrame.Action.DOWN, 500, 200);
        h.clock.advance(50);
        frame(TouchFrame.Action.MOVE, 420, 200);
        final int moved = h.mouse.size();
        h.clock.advance(2000);
        assertEquals(h.mouse.toString(), moved, h.mouse.size());
        assertTrue(h.mouse.toString(), h.mouse.stream().noneMatch(s -> s.startsWith("move 31.5")));
    }

    private long wheelClicks() {
        return h.mouse.stream().filter(s -> s.startsWith("down WHEEL_DOWN")).count();
    }

    private void edgeFlick() {
        frame(TouchFrame.Action.DOWN, 1040, 100);
        for (int i = 1; i <= 6; i++) {
            h.clock.advance(10);
            frame(TouchFrame.Action.MOVE, 1040, 100 + 20 * i);
        }
    }

    @Test
    public void aFlickOnTheEdgeCarriesOnAndStops() {
        edgeFlick();
        frame(TouchFrame.Action.UP, 1040, 220);
        final long lifted = wheelClicks();
        h.clock.advance(5000);
        assertTrue(lifted + " then " + wheelClicks(), wheelClicks() > 3 * lifted);
        final long stopped = wheelClicks();
        h.clock.advance(5000);
        assertEquals(stopped, wheelClicks());
        assertEquals(0, h.clock.pending());
    }

    @Test
    public void aFingerThatStopsFirstDoesNotGlideAndAKeyEndsOne() {
        edgeFlick();
        h.clock.advance(200);
        frame(TouchFrame.Action.UP, 1040, 220);
        final long lifted = wheelClicks();
        h.clock.advance(2000);
        assertEquals(lifted, wheelClicks());

        edgeFlick();
        frame(TouchFrame.Action.UP, 1040, 220);
        h.clock.advance(50);
        surface.keyPressed(h.clock.now());
        final long pressed = wheelClicks();
        h.clock.advance(2000);
        assertEquals(pressed, wheelClicks());
    }
}

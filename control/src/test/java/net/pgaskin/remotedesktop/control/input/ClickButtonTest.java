// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.pgaskin.remotedesktop.control.harness.Harness;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** The round button that clicks where the pointer is. */
public class ClickButtonTest {

    private Harness h;
    private ClickButton button;
    private final List<String> events = new ArrayList<>();

    @Before
    public void setUp() {
        h = Harness.improved();
        button = new ClickButton(h.cfg, h.cursor.newButtonSource(), h.clock);
        button.setViewSize(h.viewW, h.viewH);
        button.setPosition(0.5f, 0.5f);
        button.setVisible(true);
        button.setListener(new ClickButton.Listener() {
            @Override
            public void clickButtonChanged() {
            }

            @Override
            public void clickButtonClicked(Button b) {
                events.add("clicked " + b);
            }

            @Override
            public void clickButtonHeld() {
                events.add("held");
            }

            @Override
            public void clickButtonMoved(float x, float y) {
                events.add("moved");
            }
        });
        h.router.addClaim(button);
        h.reset();
    }

    private static String at(Harness h, String buttons) {
        return String.format(java.util.Locale.ROOT, "ptr %.1f,%.1f %s",
                h.cursor.x(), h.cursor.y(), buttons);
    }

    /** Down, still long enough to have hold of the button, and on by (dx,dy). */
    private void carry(float dx, float dy) {
        final float x = button.centreX(), y = button.centreY();
        h.down(0, x, y).advance(ClickButton.LONG_PRESS_MS + 10);
        for (int i = 1; i <= 10; i++) {
            h.move(0, x + dx * i / 10, y + dy * i / 10);
        }
        h.up(0).advance(1000);
    }

    @Test
    public void aTapClicksWhereThePointerIs() {
        h.cursor.setPosition(100, 200);
        h.reset();
        h.tap(button.centreX(), button.centreY());
        assertEquals(List.of(at(h, "LEFT"), at(h, "-")), h.pointer);
        assertEquals(100, h.cursor.x(), 0.01f);
        assertEquals(200, h.cursor.y(), 0.01f);
        assertEquals("the screen's gestures never saw it", List.of(), h.mouse);
        assertEquals(List.of("clicked LEFT"), events);
    }

    /** With the screen's taps being places, as the app has it. */
    @Test
    public void itIsNeverAPlaceOnTheDesktop() {
        h.cfg.touchToPoint = true;
        h.cursor.setPosition(100, 200);
        h.reset();
        h.tap(button.centreX(), button.centreY());
        assertEquals(100, h.cursor.x(), 0.01f);
        assertEquals(200, h.cursor.y(), 0.01f);
    }

    @Test
    public void twoTapsAreTwoClicks() {
        final float x = button.centreX(), y = button.centreY();
        h.down(0, x, y).up(0).advance(60).down(0, x, y).up(0).advance(1000);
        assertEquals(2, Harness.only(h.pointer, at(h, "LEFT")).size());
        assertEquals(at(h, "-"), h.pointer.get(h.pointer.size() - 1));
    }

    /** One thumb: slide to bring the pointer over, tap to click there. */
    @Test
    public void aSlideOnItMovesThePointerAndNotTheButton() {
        final float x = button.centreX(), y = button.centreY();
        final float cx = h.cursor.x(), cy = h.cursor.y();
        h.drag(0, x, y, -300, -150, 20).advance(1000);
        assertTrue(h.cursor.x() < cx - 50);
        assertTrue(h.cursor.y() < cy - 25);
        assertEquals(x, button.centreX(), 0.01f);
        assertEquals(y, button.centreY(), 0.01f);
        assertEquals("nothing was pressed", List.of(), events);
        for (String p : h.pointer) {
            assertTrue(p, p.endsWith(" -"));
        }
        h.reset();
        h.tap(x, y);
        assertEquals(List.of(at(h, "LEFT"), at(h, "-")), h.pointer);
    }

    /** A pointer being placed slowly is not a finger held still. */
    @Test
    public void aSlowSlideIsStillASlide() {
        final float x = button.centreX(), y = button.centreY();
        h.down(0, x, y);
        for (int i = 1; i <= 100; i++) {
            h.move(0, x + i, y);
        }
        h.up(0).advance(1000);
        assertEquals(List.of(), events);
        assertEquals(x, button.centreX(), 0.01f);
    }

    @Test
    public void aSlideRightAfterATapDrags() {
        final float x = button.centreX(), y = button.centreY();
        final String start = at(h, "LEFT");
        h.down(0, x, y).up(0).advance(60).drag(0, x, y, 400, 0, 40).advance(1000);
        assertEquals("pressed where the pointer was", start, h.pointer.get(0));
        // One a frame, and never let go of on the way.
        final int last = h.pointer.size() - 1;
        assertTrue("" + h.pointer, last > 5);
        final long pressed = h.pointer.stream().filter(p -> p.endsWith(" LEFT")).distinct().count();
        assertTrue("" + h.pointer, pressed > 5);
        assertTrue(h.cursor.x() > Harness.DESKTOP_W / 2f + 100);
        assertEquals("the button stayed", x, button.centreX(), 0.01f);
        assertEquals(at(h, "-"), h.pointer.get(h.pointer.size() - 1));
    }

    @Test
    public void holdingItRightClicksOnce() {
        h.down(0, button.centreX(), button.centreY()).advance(ClickButton.LONG_PRESS_MS + 10);
        assertEquals("not until it lifts", List.of("held"), events);
        assertEquals(List.of(), h.pointer);
        h.advance(1000).up(0).advance(1000);
        assertEquals(List.of("held", "clicked RIGHT"), events);
        assertEquals(List.of(at(h, "RIGHT"), at(h, "-")), h.pointer);
    }

    @Test
    public void holdingItAndThenMovingMovesTheButton() {
        final float x = button.centreX(), y = button.centreY();
        carry(-300, 150);
        assertEquals(x - 300, button.centreX(), 0.5f);
        assertEquals(y + 150, button.centreY(), 0.5f);
        assertEquals(List.of("held", "moved"), events);
        assertEquals(List.of(), h.pointer);
    }

    @Test
    public void itStaysInTheWindow() {
        carry(9000, 9000);
        assertEquals(h.viewW, button.left() + button.size(), 0.5f);
        assertEquals(h.viewH, button.top() + button.size(), 0.5f);
        button.setInsets(20, 300); // the keyboard came up
        assertEquals(h.viewH - 300, button.top() + button.size(), 0.5f);
    }

    /** It is round: the corners of its box are the desktop's. */
    @Test
    public void aTouchBesideItIsNotItsOwn() {
        h.tap(button.left() + 2, button.top() + 2);
        assertEquals(List.of(), events);
        assertFalse(h.mouse.isEmpty());
    }

    @Test
    public void hiddenItTakesNothing() {
        button.setVisible(false);
        h.tap(button.centreX(), button.centreY());
        assertEquals(List.of(), events);
        assertFalse(h.mouse.isEmpty());
    }

    @Test
    public void anotherFingerCanPointWhileItIsHeld() {
        h.down(0, button.centreX(), button.centreY());
        h.down(1, 300, 300).move(1, 400, 300).move(1, 500, 300).up(1);
        assertTrue(Harness.count(h.mouse, "move") > 0);
    }

    @Test
    public void leavingTheScreenForgetsThePress() {
        h.down(0, button.centreX(), button.centreY()).suspend().advance(1000);
        assertEquals(List.of(), events);
        assertEquals(List.of(), h.pointer);
        assertFalse(button.pressed());
    }
}

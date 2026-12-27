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

    @Test
    public void aTapClicksWhereThePointerIs() {
        h.cursor.setPosition(100, 200);
        h.reset();
        h.down(0, button.centreX(), button.centreY());
        assertEquals("nothing until the finger lifts", List.of(), h.pointer);
        h.up(0);
        assertEquals(List.of(at(h, "LEFT"), at(h, "-")), h.pointer);
        assertEquals(100, h.cursor.x(), 0.01f);
        assertEquals(200, h.cursor.y(), 0.01f);
        assertEquals("the gesture layer never saw it", List.of(), h.mouse);
    }

    @Test
    public void aSmallWobbleIsStillATap() {
        final float x = button.centreX(), y = button.centreY();
        h.down(0, x, y).move(0, x + h.cfg.dp(4), y).up(0);
        assertEquals(List.of("clicked LEFT"), events);
    }

    @Test
    public void twoTapsAreTwoClicks() {
        final float x = button.centreX(), y = button.centreY();
        h.down(0, x, y).up(0).down(0, x, y).up(0);
        assertEquals(List.of(at(h, "LEFT"), at(h, "-"), at(h, "LEFT"), at(h, "-")), h.pointer);
    }

    @Test
    public void holdingItRightClicksOnce() {
        h.down(0, button.centreX(), button.centreY()).advance(ClickButton.LONG_PRESS_MS + 10);
        assertEquals(List.of(at(h, "RIGHT"), at(h, "-")), h.pointer);
        h.advance(1000).up(0);
        assertEquals(List.of("clicked RIGHT"), events);
    }

    @Test
    public void draggingMovesItAndDoesNotClick() {
        final float x = button.centreX(), y = button.centreY();
        h.drag(0, x, y, -300, 150, 10).advance(1000);
        assertEquals(x - 300, button.centreX(), 0.5f);
        assertEquals(y + 150, button.centreY(), 0.5f);
        assertEquals(List.of("moved"), events);
        assertEquals(List.of(), h.pointer);
        assertEquals(List.of(), h.mouse);
    }

    @Test
    public void itStaysInTheWindow() {
        h.drag(0, button.centreX(), button.centreY(), 9000, 9000, 10);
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
        assertFalse(button.pressed());
    }
}

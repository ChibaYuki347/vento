// SPDX-FileCopyrightText: 2026 ChibaYuki347
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import net.pgaskin.remotedesktop.control.harness.FakeScheduler;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class HidReportsTest {

    private final FakeScheduler clock = new FakeScheduler();
    private final List<String> sent = new ArrayList<>();
    private final HidReports hid = new HidReports((id, report) -> {
        final StringBuilder sb = new StringBuilder(id == HidReports.KEYBOARD ? "k" : "m");
        int end = report.length;
        while (end > 1 && report[end - 1] == 0) {
            end--;
        }
        for (int i = 0; i < end; i++) {
            if (id == HidReports.KEYBOARD && i == 1) {
                assertEquals(0, report[i]);
                continue;
            }
            sb.append(' ').append(id == HidReports.KEYBOARD ? report[i] & 0xff : report[i]);
        }
        sent.add(sb.toString());
    }, clock);

    private void expect(String... reports) {
        assertEquals(List.of(reports), sent);
        sent.clear();
    }

    @Test
    public void aLetterIsItsKey() {
        hid.keyDown('a', 1);
        hid.keyDown('a', 1); // Android's repeat
        hid.keyUp(1);
        expect("k 0 4", "k 0");
    }

    @Test
    public void aSymbolBringsItsOwnShift() {
        hid.keyDown('!', 1);
        hid.keyUp(1);
        expect("k 2", "k 2 30", "k 0");
    }

    @Test
    public void aSymbolThatNeedsNoneLosesAHeldShift() {
        hid.keyDown(Keysym.SHIFT_L, 9);
        hid.keyDown('1', 1);
        hid.keyUp(1);
        hid.keyUp(9);
        expect("k 2", "k 0", "k 0 30", "k 2", "k 0");
    }

    @Test
    public void shiftStaysForAKeyThatIsNoCharacter() {
        hid.keyDown(Keysym.SHIFT_L, 9);
        hid.keyDown(Keysym.LEFT, 1);
        expect("k 2", "k 2 80");
    }

    @Test
    public void aShortcutHoldsItsModifiers() {
        hid.keyDown(Keysym.SUPER_L, 9);
        hid.keyDown('Z', 1);
        hid.keyUp(1);
        hid.keyUp(9);
        expect("k 8", "k 10", "k 10 29", "k 8", "k 0");
    }

    @Test
    public void rolledKeysAreBothHeld() {
        hid.keyDown('a', 1);
        hid.keyDown('b', 2);
        hid.keyUp(1);
        hid.keyUp(2);
        expect("k 0 4", "k 0 4 5", "k 0 5", "k 0");
    }

    @Test
    public void everyAsciiCharacterHasAKeyOfItsOwn() {
        final Set<Integer> keys = new HashSet<>();
        for (int c = ' '; c <= '~'; c++) {
            final int key = HidReports.key(c);
            assertNotEquals("" + (char) c, 0, key & 0xff);
            keys.add(key);
        }
        assertEquals('~' - ' ' + 1, keys.size());
        assertEquals(0x2d, HidReports.key('-') & 0xff);
        assertEquals(0x31, HidReports.key('|') & 0xff);
        assertEquals(0x33, HidReports.key(';') & 0xff);
        assertEquals(0x35, HidReports.key('`') & 0xff);
        assertEquals(0x38, HidReports.key('?') & 0xff);
    }

    @Test
    public void whatHasNoKeyIsDropped() {
        hid.keyDown(Keysym.fromUnicode(0x3042), 1);
        hid.keyUp(1);
        expect();
    }

    @Test
    public void motionIsSentOnceAFrameAndKeepsItsFractions() {
        hid.mouseMove(1.5f, 0);
        hid.mouseMove(1, -2);
        expect();
        clock.advance(16);
        expect("m 0 2 -2");
        hid.mouseMove(0.5f, 0);
        clock.advance(16);
        expect("m 0 1");
    }

    @Test
    public void motionTooFarForOneReportIsSplit() {
        hid.mouseMove(300, -130);
        clock.advance(16);
        expect("m 0 127 -127", "m 0 127 -3", "m 0 46");
    }

    @Test
    public void aClickLandsWhereThePointerGotTo() {
        hid.mouseMove(5, 0);
        hid.mouseDown(Button.RIGHT.mask());
        hid.mouseUp(Button.RIGHT.mask());
        clock.advance(50);
        expect("m 0 5", "m 2", "m 0");
    }

    @Test
    public void theWheelIsAnAxis() {
        hid.mouseDown(Button.WHEEL_DOWN.mask());
        hid.mouseUp(Button.WHEEL_DOWN.mask());
        hid.mouseDown(Button.WHEEL_RIGHT.mask());
        hid.mouseUp(Button.WHEEL_RIGHT.mask());
        expect("m 0 0 0 -1", "m 0 0 0 0 1");
    }

    @Test
    public void releaseAllLetsGoOfEverything() {
        hid.keyDown(Keysym.CONTROL_L, 9);
        hid.mouseDown(Button.LEFT.mask());
        hid.mouseMove(9, 9);
        sent.clear();
        hid.releaseAll();
        clock.advance(50);
        hid.keyUp(9);
        expect("k 0", "m 0");
    }

    /** The bits each report's fields add up to have to be the bytes sent. */
    @Test
    public void theDescriptorDescribesTheReports() {
        final byte[] d = HidReports.descriptor();
        final int[] bits = new int[3];
        int id = 0, size = 0, count = 0, depth = 0;
        for (int i = 0; i < d.length; ) {
            final int tag = d[i] & 0xfc, length = (d[i] & 3) == 3 ? 4 : d[i] & 3;
            final int value = length > 0 ? d[i + 1] & 0xff : 0;
            switch (tag) {
                case 0x84 -> id = value;
                case 0x74 -> size = value;
                case 0x94 -> count = value;
                case 0x80 -> bits[id] += size * count;
                case 0xa0 -> depth++;
                case 0xc0 -> depth--;
                default -> { }
            }
            i += 1 + length;
        }
        assertEquals(0, depth);
        assertEquals(8 * 8, bits[HidReports.KEYBOARD]);
        assertEquals(5 * 8, bits[HidReports.MOUSE]);
    }
}

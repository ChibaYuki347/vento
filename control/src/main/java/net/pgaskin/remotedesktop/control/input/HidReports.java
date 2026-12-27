// SPDX-FileCopyrightText: 2026 ChibaYuki347
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Keysyms and pointer motion as the reports of a USB HID keyboard and mouse,
 * for being one to another device over Bluetooth.
 *
 * <p>A HID keyboard sends keys, not characters, and the far end applies its own
 * layout. That is taken to be a US one, so {@code !} goes out as Shift and 1
 * whatever was pressed here to get it, and a character that is on no US key is
 * dropped.
 */
public final class HidReports implements KeySink, MouseSink {

    /** Takes finished reports, without the report id. */
    public interface Out {
        void send(int reportId, byte[] report);
    }

    public static final int KEYBOARD = 1, MOUSE = 2;

    private static final int CTRL = 0x01, SHIFT = 0x02, ALT = 0x04, GUI = 0x08;
    private static final int RIGHT = 4; // the right-hand modifiers are this many bits up
    private static final int ANY_SHIFT = SHIFT | SHIFT << RIGHT;

    private static final int KEYS = 6;

    /** The report descriptor: the two collections the reports below fill in. */
    public static byte[] descriptor() {
        final int[] d = {
                0x05, 0x01, 0x09, 0x06, 0xa1, 0x01,       // Generic Desktop, Keyboard, Application
                0x85, KEYBOARD,
                0x05, 0x07, 0x19, 0xe0, 0x29, 0xe7,       // modifiers: eight bits
                0x15, 0x00, 0x25, 0x01,
                0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
                0x75, 0x08, 0x95, 0x01, 0x81, 0x01,       // a reserved byte
                0x05, 0x08, 0x19, 0x01, 0x29, 0x05,       // the lock lights, as output
                0x75, 0x01, 0x95, 0x05, 0x91, 0x02,
                0x75, 0x03, 0x95, 0x01, 0x91, 0x01,
                0x05, 0x07, 0x19, 0x00, 0x29, 0x73,       // six keys, up to F24
                0x15, 0x00, 0x25, 0x73,
                0x75, 0x08, 0x95, KEYS, 0x81, 0x00,
                0xc0,
                0x05, 0x01, 0x09, 0x02, 0xa1, 0x01,       // Generic Desktop, Mouse, Application
                0x85, MOUSE,
                0x09, 0x01, 0xa1, 0x00,                   // Pointer, Physical
                0x05, 0x09, 0x19, 0x01, 0x29, 0x05,       // five buttons
                0x15, 0x00, 0x25, 0x01,
                0x75, 0x01, 0x95, 0x05, 0x81, 0x02,
                0x75, 0x03, 0x95, 0x01, 0x81, 0x01,
                0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38, // X, Y, Wheel
                0x15, 0x81, 0x25, 0x7f,
                0x75, 0x08, 0x95, 0x03, 0x81, 0x06,
                0x05, 0x0c, 0x0a, 0x38, 0x02,             // Consumer, AC Pan
                0x95, 0x01, 0x81, 0x06,
                0xc0, 0xc0,
        };
        final byte[] b = new byte[d.length];
        for (int i = 0; i < d.length; i++) {
            b[i] = (byte) d[i];
        }
        return b;
    }

    private final Out out;
    private final Scheduler scheduler;
    private final Runnable flush = this::flushMotion;

    /** What is held, by key id and in the order pressed, as {@link #key} has it. */
    private final Map<Integer, Integer> held = new LinkedHashMap<>();
    private int sentModifiers;

    private int buttons;
    private float dx, dy;                // not sent yet

    public HidReports(Out out, Scheduler scheduler) {
        this.out = out;
        this.scheduler = scheduler;
    }

    // ---- the keyboard ------------------------------------------------------

    @Override
    public void keyDown(int keysym, int keyId) {
        final int key = key(keysym);
        // The far end repeats a held key by itself.
        if (key == 0 || held.containsKey(keyId)) {
            return;
        }
        held.put(keyId, key);
        final int modifiers = modifiers();
        if (modifiers != sentModifiers) {
            // Ahead of the key, as fingers do it.
            held.remove(keyId);
            sendKeys(modifiers);
            held.put(keyId, key);
        }
        if (usage(key) != 0) {
            sendKeys(modifiers);
        }
    }

    @Override
    public void keyUp(int keyId) {
        if (held.remove(keyId) != null) {
            sendKeys(modifiers());
        }
    }

    private void sendKeys(int modifiers) {
        final byte[] report = new byte[2 + KEYS];
        report[0] = (byte) modifiers;
        int n = 2;
        for (int key : held.values()) {
            if (usage(key) != 0 && n < report.length) {
                report[n++] = (byte) usage(key);
            }
        }
        sentModifiers = modifiers;
        out.send(KEYBOARD, report);
    }

    /**
     * The modifier keys held, except that Shift is whatever the character
     * pressed last needs: this keyboard's has already been applied to it.
     */
    private int modifiers() {
        int modifiers = 0, character = 0;
        for (int key : held.values()) {
            if (usage(key) == 0) {
                modifiers |= key >> 8 & 0xff;
            } else if ((key & CHARACTER) != 0) {
                character = key;
            }
        }
        return character == 0 ? modifiers : modifiers & ~ANY_SHIFT | character >> 8 & SHIFT;
    }

    // A key as an int: its usage, or 0 for a modifier; above that the modifier
    // it is or needs; and whether it is a character.
    private static final int CHARACTER = 1 << 16;

    private static int usage(int key) {
        return key & 0xff;
    }

    private static int character(int usage, boolean shift) {
        return CHARACTER | (shift ? SHIFT << 8 : 0) | usage;
    }

    /** The US key for a keysym, or {@code 0} if there is none. */
    static int key(int keysym) {
        if (keysym >= 'a' && keysym <= 'z') {
            return character(0x04 + keysym - 'a', false);
        }
        if (keysym >= 'A' && keysym <= 'Z') {
            return character(0x04 + keysym - 'A', true);
        }
        if (keysym > ' ' && keysym <= '~') {
            // In usage order from 0x1e, with the one non-character key, Enter
            // to Space, and the non-US key between them left out.
            final String plain = "1234567890" + "\0\0\0\0\0" + "-=[]\\" + "\0" + ";'`,./";
            final String shifted = "!@#$%^&*()" + "\0\0\0\0\0" + "_+{}|" + "\0" + ":\"~<>?";
            final int p = plain.indexOf(keysym), s = shifted.indexOf(keysym);
            return p >= 0 ? character(0x1e + p, false) : character(0x1e + s, true);
        }
        if (keysym >= Keysym.F1 && keysym <= Keysym.f(12)) {
            return 0x3a + keysym - Keysym.F1;
        }
        if (keysym >= Keysym.f(13) && keysym <= Keysym.f(24)) {
            return 0x68 + keysym - Keysym.f(13);
        }
        return switch (keysym) {
            case Keysym.CONTROL_L -> CTRL << 8;
            case Keysym.SHIFT_L -> SHIFT << 8;
            case Keysym.ALT_L -> ALT << 8;
            case Keysym.SUPER_L -> GUI << 8;
            case Keysym.CONTROL_R -> CTRL << RIGHT << 8;
            case Keysym.SHIFT_R -> SHIFT << RIGHT << 8;
            case Keysym.ISO_LEVEL3_SHIFT -> ALT << RIGHT << 8;
            case Keysym.SUPER_R -> GUI << RIGHT << 8;
            case Keysym.RETURN, Keysym.KP_ENTER -> 0x28;
            case Keysym.ESCAPE -> 0x29;
            case Keysym.BACKSPACE -> 0x2a;
            case Keysym.TAB -> 0x2b;
            case ' ' -> 0x2c;
            case Keysym.INSERT -> 0x49;
            case Keysym.HOME -> 0x4a;
            case Keysym.PAGE_UP -> 0x4b;
            case Keysym.DELETE -> 0x4c;
            case Keysym.END -> 0x4d;
            case Keysym.PAGE_DOWN -> 0x4e;
            case Keysym.RIGHT -> 0x4f;
            case Keysym.LEFT -> 0x50;
            case Keysym.DOWN -> 0x51;
            case Keysym.UP -> 0x52;
            default -> 0;
        };
    }

    // ---- the mouse ---------------------------------------------------------

    /** Sent once a frame: the radio carries fewer reports than a finger makes. */
    @Override
    public void mouseMove(float dx, float dy) {
        this.dx += dx;
        this.dy += dy;
        scheduler.postFrame(flush);
    }

    private void flushMotion() {
        int x = (int) dx, y = (int) dy;
        dx -= x;
        dy -= y;
        while (x != 0 || y != 0) {
            final int sx = clamp(x), sy = clamp(y);
            sendMouse(sx, sy, 0, 0);
            x -= sx;
            y -= sy;
        }
    }

    private static int clamp(int v) {
        return Math.max(-127, Math.min(127, v));
    }

    @Override
    public void mouseDown(int mask) {
        scheduler.removeFrame(flush);
        flushMotion();
        final int pressed = buttons | hidButtons(mask);
        if (pressed != buttons) {
            buttons = pressed;
            sendMouse(0, 0, 0, 0);
        }
        final int wheel = (Button.WHEEL_UP.in(mask) ? 1 : 0) - (Button.WHEEL_DOWN.in(mask) ? 1 : 0);
        final int pan = (Button.WHEEL_RIGHT.in(mask) ? 1 : 0) - (Button.WHEEL_LEFT.in(mask) ? 1 : 0);
        if (wheel != 0 || pan != 0) {
            sendMouse(0, 0, wheel, pan);
        }
    }

    @Override
    public void mouseUp(int mask) {
        scheduler.removeFrame(flush);
        flushMotion();
        final int left = buttons & ~hidButtons(mask);
        if (left != buttons) {
            buttons = left;
            sendMouse(0, 0, 0, 0);
        }
    }

    private void sendMouse(int x, int y, int wheel, int pan) {
        out.send(MOUSE, new byte[]{(byte) buttons, (byte) x, (byte) y, (byte) wheel, (byte) pan});
    }

    /** HID numbers the right button second and the middle one third. */
    private static int hidButtons(int mask) {
        return (Button.LEFT.in(mask) ? 1 : 0) | (Button.RIGHT.in(mask) ? 2 : 0)
                | (Button.MIDDLE.in(mask) ? 4 : 0) | (Button.BACK.in(mask) ? 8 : 0)
                | (Button.FORWARD.in(mask) ? 16 : 0);
    }

    /** Lets go of everything, and says so whether or not anything was held. */
    public void releaseAll() {
        scheduler.removeFrame(flush);
        dx = dy = 0;
        held.clear();
        buttons = 0;
        sendKeys(0);
        sendMouse(0, 0, 0, 0);
    }
}

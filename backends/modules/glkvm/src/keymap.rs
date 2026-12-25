// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

//! X11 keysyms in, the browser's key names out, which is how kvmd's API names
//! the positions of a USB keyboard.
//!
//! A position is not a character: the controlled computer's layout decides
//! what one means, so the layout has to be known here to press the right one.

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Layout {
    #[default]
    Us,
    Jis,
}

/// A key to press, and whether its character needs Shift: `None` for one that
/// means the same either way.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Key {
    pub name: &'static str,
    pub shift: Option<bool>,
}

type Row = (&'static str, char, char);

const LETTERS: [&str; 26] = [
    "KeyA", "KeyB", "KeyC", "KeyD", "KeyE", "KeyF", "KeyG", "KeyH", "KeyI", "KeyJ", "KeyK", "KeyL", "KeyM", "KeyN",
    "KeyO", "KeyP", "KeyQ", "KeyR", "KeyS", "KeyT", "KeyU", "KeyV", "KeyW", "KeyX", "KeyY", "KeyZ",
];

const US: &[Row] = &[
    ("Backquote", '`', '~'),
    ("Digit1", '1', '!'),
    ("Digit2", '2', '@'),
    ("Digit3", '3', '#'),
    ("Digit4", '4', '$'),
    ("Digit5", '5', '%'),
    ("Digit6", '6', '^'),
    ("Digit7", '7', '&'),
    ("Digit8", '8', '*'),
    ("Digit9", '9', '('),
    ("Digit0", '0', ')'),
    ("Minus", '-', '_'),
    ("Equal", '=', '+'),
    ("BracketLeft", '[', '{'),
    ("BracketRight", ']', '}'),
    ("Backslash", '\\', '|'),
    ("Semicolon", ';', ':'),
    ("Quote", '\'', '"'),
    ("Comma", ',', '<'),
    ("Period", '.', '>'),
    ("Slash", '/', '?'),
];

const JIS: &[Row] = &[
    ("Digit1", '1', '!'),
    ("Digit2", '2', '"'),
    ("Digit3", '3', '#'),
    ("Digit4", '4', '$'),
    ("Digit5", '5', '%'),
    ("Digit6", '6', '&'),
    ("Digit7", '7', '\''),
    ("Digit8", '8', '('),
    ("Digit9", '9', ')'),
    ("Digit0", '0', '0'),
    ("Minus", '-', '='),
    ("Equal", '^', '~'),
    ("IntlYen", '\\', '|'),
    ("BracketLeft", '@', '`'),
    ("BracketRight", '[', '{'),
    ("Semicolon", ';', '+'),
    ("Quote", ':', '*'),
    // Where a US keyboard has its backslash.
    ("Backslash", ']', '}'),
    ("Comma", ',', '<'),
    ("Period", '.', '>'),
    ("Slash", '/', '?'),
    ("IntlRo", '\\', '_'),
];

pub fn key(keysym: u32, layout: Layout) -> Option<Key> {
    if let Some(name) = named(keysym) {
        return Some(Key { name, shift: None });
    }
    // Latin-1 is itself, the rest is 0x01000000 and the code point.
    let c = char::from_u32(match keysym {
        0x20..=0xff => keysym,
        0x0100_0000..=0x0110_ffff => keysym & 0x00ff_ffff,
        _ => return None,
    })?;
    if c.is_ascii_alphabetic() {
        return Some(Key {
            name: LETTERS[(c.to_ascii_lowercase() as u8 - b'a') as usize],
            shift: Some(c.is_ascii_uppercase()),
        });
    }
    let c = if c == '¥' { '\\' } else { c };
    let rows = match layout {
        Layout::Us => US,
        Layout::Jis => JIS,
    };
    rows.iter().find_map(|&(name, plain, shifted)| {
        let shift = match c {
            _ if c == plain => false,
            _ if c == shifted => true,
            _ => return None,
        };
        Some(Key { name, shift: Some(shift) })
    })
}

fn named(keysym: u32) -> Option<&'static str> {
    const F: [&str; 12] = ["F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10", "F11", "F12"];
    const KEYPAD: [&str; 10] = [
        "Numpad0", "Numpad1", "Numpad2", "Numpad3", "Numpad4", "Numpad5", "Numpad6", "Numpad7", "Numpad8", "Numpad9",
    ];
    Some(match keysym {
        0x20 => "Space",
        0xff08 => "Backspace",
        0xff09 => "Tab",
        0xff0d => "Enter",
        0xff13 => "Pause",
        0xff14 => "ScrollLock",
        0xff1b => "Escape",
        0xff22 => "NonConvert",
        0xff23 => "Convert",
        0xff27 => "KanaMode",
        0xff2a => "Backquote", // Zenkaku_Hankaku
        0xff50 => "Home",
        0xff51 => "ArrowLeft",
        0xff52 => "ArrowUp",
        0xff53 => "ArrowRight",
        0xff54 => "ArrowDown",
        0xff55 => "PageUp",
        0xff56 => "PageDown",
        0xff57 => "End",
        0xff61 => "PrintScreen",
        0xff63 => "Insert",
        0xff67 => "ContextMenu",
        0xff7f => "NumLock",
        0xff8d => "NumpadEnter",
        0xffaa => "NumpadMultiply",
        0xffab => "NumpadAdd",
        0xffad => "NumpadSubtract",
        0xffae => "NumpadDecimal",
        0xffaf => "NumpadDivide",
        0xffb0..=0xffb9 => KEYPAD[(keysym - 0xffb0) as usize],
        0xffbe..=0xffc9 => F[(keysym - 0xffbe) as usize],
        0xffe1 => "ShiftLeft",
        0xffe2 => "ShiftRight",
        0xffe3 => "ControlLeft",
        0xffe4 => "ControlRight",
        0xffe5 => "CapsLock",
        0xffe7 | 0xffeb => "MetaLeft",
        0xffe8 | 0xffec => "MetaRight",
        0xffe9 => "AltLeft",
        0xffea | 0xfe03 => "AltRight",
        0xffff => "Delete",
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn of(c: char, layout: Layout) -> (&'static str, bool) {
        let key = key(c as u32, layout).unwrap_or_else(|| panic!("no key for {c}"));
        (key.name, key.shift.unwrap())
    }

    #[test]
    fn the_same_character_is_elsewhere_on_a_japanese_keyboard() {
        assert_eq!(of('@', Layout::Us), ("Digit2", true));
        assert_eq!(of('@', Layout::Jis), ("BracketLeft", false));
        assert_eq!(of(':', Layout::Us), ("Semicolon", true));
        assert_eq!(of(':', Layout::Jis), ("Quote", false));
        assert_eq!(of('_', Layout::Jis), ("IntlRo", true));
        assert_eq!(of('0', Layout::Jis), ("Digit0", false));
        assert_eq!(of('Q', Layout::Jis), ("KeyQ", true));
    }

    #[test]
    fn every_ascii_character_has_a_key_on_both() {
        for layout in [Layout::Us, Layout::Jis] {
            for c in 0x20..0x7fu32 {
                assert!(key(c, layout).is_some(), "{:?} on {layout:?}", char::from_u32(c));
            }
        }
    }

    #[test]
    fn what_is_on_no_keyboard_is_no_key() {
        assert_eq!(key(0x0100_3042, Layout::Jis), None, "hiragana");
        assert_eq!(key(0xffed, Layout::Us), None);
        assert_eq!(key(0xff0d, Layout::Us), Some(Key { name: "Enter", shift: None }));
    }
}

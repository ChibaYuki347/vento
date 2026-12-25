// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

//! The GL.iNet KVM backend's entry in the catalog.

use crate::catalog::About;
use crate::options::{Scope, Spec, bool, choice, choices, text};
use crate::trust::Pinning;

pub static GLKVM: About = About {
    id: "glkvm",
    name: "GL.iNet KVM",
    short_name: "KVM",
    description: "Controls a computer through a GL.iNet Comet KVM, including its BIOS and sign-in screen. No clipboard.",
    order: 50,
    pinning: Pinning::ADDRESS,
    user_has_domain: false,
    saves_identity: false,
    options: OPTIONS,
};

pub static OPTIONS: &[Spec] = &[
    // A KVM is a keyboard: it sends positions, and the computer's own layout
    // says what they mean.
    choices(
        "Layout",
        "Keyboard layout",
        Some("The layout set on the controlled computer."),
        "us",
        Scope::Connection,
        true,
        &[choice("us", "US"), choice("jp", "Japanese (JIS)")],
    ),
    text(
        "MacPorts",
        "Mac ports",
        "Port numbers with a Mac, like 2 or 1,3, where Sym is Cmd and あ/A is Ctrl+Space. Empty: ports with \"mac\" in their name.",
        "",
        Scope::Connection,
        true,
    ),
    bool(
        "ViewOnly",
        "View only",
        "Do not send input events.",
        false,
        Scope::Connection,
        true,
    ),
];

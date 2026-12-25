// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

//! A client for GL.iNet's KVMs, whose firmware is a derivative of PiKVM
//! (<https://github.com/gl-inet/glkvm>). What the device's own web page uses:
//!
//! | | |
//! |---|---|
//! | Login | `POST /api/auth/login`, answered with a token sent back as a cookie |
//! | Input, state | the WebSocket `/api/ws`: binary input events out, JSON state in |
//! | Picture | the WebSocket `/api/media/ws`: H.264 access units |
//! | Computers | `POST /api/switch/set_active`, shown as the session's displays |
//!
//! The certificate is self-signed (and expired as shipped), so it is pinned.

pub mod backend;
mod client;
mod error;
pub mod http;
pub mod keymap;
pub mod sps;

// The same picture as RustDesk's: whole video frames, swapped in.
#[path = "../../rustdesk/src/framebuffer.rs"]
pub mod framebuffer;

#[cfg(target_os = "android")]
platform_android::natives!(
    class = c"net/pgaskin/remotedesktop/backend/glkvm/GlKvmNatives",
    kind = backend::KIND,
    decoders = || Some(std::sync::Arc::new(platform_android::mediacodec::MediaCodec)),
    audio = || None,
);

pub use client::{Client, Config, SHORTCUT};
pub use error::{Error, Result};

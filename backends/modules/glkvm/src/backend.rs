// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

//! The KVM client as a [`Backend`](api::backend::Backend). The computers on
//! the KVM's ports are the session's displays.

use crate::framebuffer::Framebuffer;
use crate::http::Host;
use crate::keymap::Layout;
use crate::{Client, Config};
use api::backend::{Backend, ConnectionFact, Credentials, Facts, Field, Monitor, Picture, Traffic};
use api::events::{Feed, Mailbox};
use api::kind::{CONNECT_TIMEOUT_MS, Connect, Kind};
use api::options::Options;
use runtime::{Bridge, Runner};
use std::sync::{Arc, Mutex};
use std::time::Duration;

pub static KIND: Kind = Kind {
    about: &api::catalog::GLKVM,
    version: || env!("CARGO_PKG_VERSION").to_string(),
    create,
    forget: None,
};

/// The app names the displays by these rows (`ConnectionPanel`).
const PORTS: [&str; 16] = [
    "Port 1", "Port 2", "Port 3", "Port 4", "Port 5", "Port 6", "Port 7", "Port 8", "Port 9", "Port 10", "Port 11",
    "Port 12", "Port 13", "Port 14", "Port 15", "Port 16",
];

struct GlKvm {
    session: Runner<Client>,
    mailbox: Arc<Mailbox>,
    options: Mutex<Options>,
}

fn create(c: &Connect) -> Result<Arc<dyn Backend>, String> {
    let config = Config {
        host: Host::parse(c.address)?,
        user: c.user.to_string(),
        password: c.password.map(String::from),
        connect_timeout: Duration::from_millis(CONNECT_TIMEOUT_MS as u64),
    };
    let client = Client::new(c.decoders.clone().ok_or("no video decoder to hand the picture to")?);
    for key in ["Layout", "MacPorts", "ViewOnly"] {
        apply(&client, c.options, key);
    }
    Ok(Arc::new(GlKvm {
        session: Runner::start(Arc::new(client), config, Bridge::new(Feed(Arc::clone(&c.mailbox)))),
        mailbox: Arc::clone(&c.mailbox),
        options: Mutex::new(c.options.clone()),
    }))
}

fn apply(client: &Client, options: &Options, key: &str) {
    match key {
        "Layout" => client.set_layout(match options.get(key) {
            "jp" => Layout::Jis,
            _ => Layout::Us,
        }),
        "MacPorts" => client.set_macs(options.get(key)),
        "ViewOnly" => client.set_view_only(options.bool(key)),
        _ => {}
    }
}

impl GlKvm {
    fn framebuffer(&self) -> std::sync::RwLockReadGuard<'_, Framebuffer> {
        self.session.client.framebuffer().read().unwrap()
    }
}

impl Backend for GlKvm {
    fn pointer(&self, x: i32, y: i32, button_mask: i32) {
        self.session.client.pointer(x, y, button_mask);
    }

    fn pointer_relative(&self, dx: i32, dy: i32, button_mask: i32) {
        self.session.client.pointer_relative(dx, dy, button_mask);
    }

    fn key_down(&self, keysym: u32, key_id: i64) {
        self.session.client.key_down(keysym, key_id);
    }

    fn key_up(&self, key_id: i64) {
        self.session.client.key_up(key_id);
    }

    fn release_all_keys(&self) {
        self.session.client.release_all_keys();
    }

    fn focus(&self, _focused: bool) {}

    fn set_view_only(&self, view_only: bool) {
        self.set_option("ViewOnly", if view_only { "true" } else { "false" });
    }

    fn clipboard(&self, _text: &str) {}

    /// The computer sees a keyboard and a mouse, which carry none.
    fn carries_clipboard(&self) -> Option<bool> {
        Some(false)
    }

    fn request_display(&self, index: i32) {
        if let Ok(port) = usize::try_from(index) {
            self.session.client.show_port(port);
        }
    }

    fn set_option(&self, key: &str, value: &str) {
        let mut options = self.options.lock().unwrap();
        options.set(key, value);
        apply(&self.session.client, &options, key);
    }

    fn facts(&self) -> Facts {
        let (width, height) = self.mailbox.size();
        let (ports, active) = match self.mailbox.connected() {
            true => self.session.client.ports(),
            false => Default::default(),
        };
        // Every port has the size of the picture there is: a port's own is
        // not known until it is shown.
        let flat = [0, 0, width as i32, height as i32].repeat(ports.len());
        Facts {
            width,
            height,
            displays: Monitor::from_flat(&flat),
            display: if ports.is_empty() { -1 } else { active as i32 },
            view_only: self.options.lock().unwrap().bool("ViewOnly"),
            pointer_relative: self.session.client.is_relative(),
            ..Facts::default()
        }
    }

    fn info(&self) -> Vec<ConnectionFact> {
        if !self.mailbox.connected() {
            return Vec::new();
        }
        let client = &self.session.client;
        let info = client.info();
        let (ports, active) = client.ports();
        let mut facts = Vec::new();
        if let Some(name) = ports.get(active).filter(|name| !name.is_empty()) {
            facts.push(ConnectionFact::of(Field::DesktopName, "Desktop", name));
        }
        facts.push(ConnectionFact::of(Field::Security, "Security", &info.security));
        facts.push(ConnectionFact::of(Field::Encoding, "Encoding", &info.encoding));
        facts.extend(self.traffic().map(ConnectionFact::data));
        for (port, (label, name)) in PORTS.into_iter().zip(&ports).enumerate() {
            let value = match (client.without_signal(port), name.is_empty()) {
                (false, _) => name.clone(),
                (true, true) => "no signal".into(),
                (true, false) => format!("{name} · no signal"),
            };
            facts.push(ConnectionFact::diagnostic(Field::Other, label, &value));
        }
        facts
    }

    fn traffic(&self) -> Option<Traffic> {
        let (received, sent) = self.session.client.traffic();
        Some(Traffic {
            received,
            sent: Some(sent),
        })
    }

    fn decoder_status(&self) -> Option<String> {
        self.session.client.decoder_status()
    }

    fn read_region(
        &self,
        x: usize,
        y: usize,
        width: usize,
        height: usize,
        dst: &mut [u8],
        dst_stride: usize,
        dst_x: usize,
        dst_y: usize,
    ) -> bool {
        let start = dst_y * dst_stride + dst_x * 4;
        if start > dst.len() {
            return false;
        }
        self.framebuffer().read_rgba(x, y, width, height, &mut dst[start..], dst_stride)
    }

    fn thumbnail(&self, step: usize) -> Option<Picture> {
        let (w, h, words) = self.framebuffer().thumbnail(step.max(1))?;
        Some(Picture::from_words(w, h, &words))
    }

    fn answer_credentials(&self, credentials: Option<Credentials>) {
        self.session.answer_credentials(credentials);
    }

    fn answer_trust(&self, accept: bool) {
        self.session.answer_trust(accept);
    }

    fn disconnect(&self) {
        self.session.disconnect();
    }

    fn destroy(&self) {
        self.session.destroy();
    }
}

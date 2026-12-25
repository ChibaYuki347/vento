// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

//! The session: login, the two WebSockets, and what goes each way on them.
//!
//! Three threads: the session's own reads the picture (and is the only one to
//! call the [`Handler`]), one reads the KVM's state, and one writes everything,
//! so that the app's input never waits for the network.

use crate::error::{Error, Result};
use crate::framebuffer::{Back, Framebuffer};
use crate::http::{self, Connection, Host, Message, Socket};
use crate::keymap::{self, Layout};
use crate::sps;
use runtime::media::video::{Codec, Decoder, Decoders};
use runtime::tls::stream::Handle;
use runtime::{Handler, Hangup};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::io::Write;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender, channel};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

/// The keysym (Hyper_L, which no key here sends) of a shortcut key that is Cmd
/// on a port with a Mac and Ctrl on any other.
pub const SHORTCUT: u32 = 0xffed;
/// The keysym (Hyper_R) of the whole shortcut that switches the language typed:
/// Ctrl+Space on a port with a Mac and Alt+` on any other.
pub const LANGUAGE: u32 = 0xffee;

/// How often an idle connection is asked whether it is there. It also keeps
/// the login from expiring.
const PING_EVERY: Duration = Duration::from_secs(10);
const SILENT: Duration = Duration::from_secs(35);
/// How often a reading thread looks up from an idle socket.
const POLL: Duration = Duration::from_millis(500);
/// How long to wait for a picture before showing a session without one, which
/// can still be typed at or switched to another port.
const PICTURE: Duration = Duration::from_secs(6);
const NO_PICTURE: (usize, usize) = (1280, 720);
/// How long a computer has after a switch to send a picture, and how much of
/// that time what comes may still be the last computer's, on its way here.
const SWITCHED: Duration = Duration::from_secs(5);
const SETTLED: Duration = Duration::from_secs(1);
/// How long the KVM's video input may be without a signal before that is said:
/// a switch and a change of resolution interrupt it as well.
const OFFLINE: Duration = Duration::from_secs(3);
/// How long the login may wait for a tap on the KVM's own screen.
const APPROVAL: Duration = Duration::from_secs(120);

const OP_PING: u8 = 0;
const OP_KEY: u8 = 1;
const OP_BUTTON: u8 = 2;
const OP_MOVE: u8 = 3;
const OP_RELATIVE: u8 = 4;
const OP_WHEEL: u8 = 5;
/// The same number on the picture's socket.
const OP_KEY_FRAME: u8 = 1;
const OP_FRAME: u8 = 1;

pub struct Config {
    pub host: Host,
    /// Empty for the KVM's only account, `admin`.
    pub user: String,
    pub password: Option<String>,
    pub connect_timeout: Duration,
}

enum Out {
    Input(Vec<u8>),
    /// Input that a newer one replaces.
    Move(Vec<u8>),
    KeyFrame,
    Port(usize),
}

#[derive(Default)]
struct State {
    ports: Vec<String>,
    active: usize,
    /// Which ports have a video signal, where the KVM says.
    links: Vec<bool>,
    /// When the computer shown was switched to.
    switched: Option<Instant>,
    /// Whether the video input has had a signal, and since when it has none.
    was_online: bool,
    offline: Option<Instant>,
}

impl State {
    /// Whether the computer shown sends no picture, by when the last frame came.
    ///
    /// The KVM goes on showing the last computer's picture, or nothing new,
    /// which looks as if it had not switched.
    fn no_picture(&self, now: Instant, last: Option<Instant>) -> bool {
        let offline = self.offline.is_some_and(|since| now.duration_since(since) > OFFLINE);
        let unanswered = self.switched.is_some_and(|at| {
            now.duration_since(at) > SWITCHED && last.is_none_or(|last| last < at + SETTLED)
        });
        offline || unanswered
    }
}

#[derive(Default)]
struct Keys {
    /// By the app's key id: what was pressed for it.
    held: HashMap<i64, &'static str>,
}

impl Keys {
    fn holds(&self, names: &[&str]) -> bool {
        self.held.values().any(|k| names.contains(k))
    }
}

#[derive(Clone, Default)]
pub struct Info {
    pub security: String,
    pub encoding: String,
}

pub struct Client {
    decoders: Arc<dyn Decoders>,
    framebuffer: RwLock<Framebuffer>,
    hangup: Hangup,
    closing: AtomicBool,
    /// Why a thread other than the session's hung up.
    failure: Mutex<Option<Error>>,
    out: Mutex<Option<Sender<Out>>>,
    state: Mutex<State>,
    keys: Mutex<Keys>,
    pointer: Mutex<(i32, i32, i32)>,
    relative: AtomicBool,
    view_only: AtomicBool,
    layout: Mutex<Layout>,
    /// Port numbers from 1; empty goes by the ports' names.
    macs: Mutex<Vec<usize>>,
    info: Mutex<Info>,
    decoder_status: Mutex<Option<String>>,
    received: AtomicU64,
    sent: AtomicU64,
}

impl Client {
    pub fn new(decoders: Arc<dyn Decoders>) -> Client {
        Client {
            decoders,
            framebuffer: RwLock::default(),
            hangup: Hangup::new(),
            closing: AtomicBool::new(false),
            failure: Mutex::default(),
            out: Mutex::default(),
            state: Mutex::default(),
            keys: Mutex::default(),
            pointer: Mutex::default(),
            relative: AtomicBool::new(false),
            view_only: AtomicBool::new(false),
            layout: Mutex::default(),
            macs: Mutex::default(),
            info: Mutex::default(),
            decoder_status: Mutex::default(),
            received: AtomicU64::new(0),
            sent: AtomicU64::new(0),
        }
    }

    pub fn framebuffer(&self) -> &RwLock<Framebuffer> {
        &self.framebuffer
    }

    pub fn info(&self) -> Info {
        self.info.lock().unwrap().clone()
    }

    pub fn decoder_status(&self) -> Option<String> {
        self.decoder_status.lock().unwrap().clone()
    }

    pub fn traffic(&self) -> (u64, u64) {
        (self.received.load(Ordering::Relaxed), self.sent.load(Ordering::Relaxed))
    }

    pub fn is_relative(&self) -> bool {
        self.relative.load(Ordering::Relaxed)
    }

    /// The ports' names and which is shown; empty where the KVM has one
    /// computer.
    pub fn ports(&self) -> (Vec<String>, usize) {
        let state = self.state.lock().unwrap();
        (state.ports.clone(), state.active)
    }

    /// Whether the KVM says that a port has no video signal. Only believed
    /// where it reports one for some other port.
    pub fn without_signal(&self, port: usize) -> bool {
        let state = self.state.lock().unwrap();
        state.links.len() == state.ports.len() && state.links.contains(&true) && !state.links[port]
    }

    pub fn set_layout(&self, layout: Layout) {
        *self.layout.lock().unwrap() = layout;
    }

    /// The ports with a Mac, as the option is written: `1, 3`.
    pub fn set_macs(&self, ports: &str) {
        *self.macs.lock().unwrap() = ports
            .split(|c: char| !c.is_ascii_digit())
            .filter_map(|n| n.parse().ok())
            .collect();
    }

    pub fn set_view_only(&self, view_only: bool) {
        if view_only {
            self.release_all_keys();
        }
        self.view_only.store(view_only, Ordering::Relaxed);
    }

    fn on_a_mac(&self) -> bool {
        let state = self.state.lock().unwrap();
        let macs = self.macs.lock().unwrap();
        match macs.is_empty() {
            false => macs.contains(&(state.active + 1)),
            true => state
                .ports
                .get(state.active)
                .is_some_and(|name| name.to_lowercase().contains("mac")),
        }
    }

    // ---- input ---------------------------------------------------------------

    fn send(&self, out: Out) {
        if let Some(to) = &*self.out.lock().unwrap() {
            let _ = to.send(out);
        }
    }

    fn input(&self, op: u8, payload: &[u8]) {
        let mut event = vec![op];
        event.extend_from_slice(payload);
        self.send(Out::Input(event));
    }

    fn key(&self, name: &str, down: bool) {
        self.input(OP_KEY, &named(name, down));
    }

    pub fn key_down(&self, keysym: u32, id: i64) {
        if self.view_only.load(Ordering::Relaxed) {
            return;
        }
        if keysym == LANGUAGE {
            let (with, key) = match self.on_a_mac() {
                true => ("ControlLeft", "Space"),
                false => ("AltLeft", "Backquote"),
            };
            for (name, down) in [(with, true), (key, true), (key, false), (with, false)] {
                self.key(name, down);
            }
            return;
        }
        let keysym = match keysym {
            SHORTCUT if self.on_a_mac() => 0xffeb,
            SHORTCUT => 0xffe3,
            other => other,
        };
        let Some(key) = keymap::key(keysym, *self.layout.lock().unwrap()) else {
            // At trace level, since a keysym reveals what was typed.
            log::trace!("no key for keysym {keysym:#x}");
            return;
        };
        let mut keys = self.keys.lock().unwrap();
        let shifts: Vec<&'static str> = ["ShiftLeft", "ShiftRight"]
            .into_iter()
            .filter(|&s| keys.holds(&[s]))
            .collect();
        // With a shortcut's modifier held the character does not matter, and
        // Shift is part of the shortcut. Nor is Shift taken off a letter.
        let shortcut = keys.holds(&["ControlLeft", "ControlRight", "AltLeft", "MetaLeft", "MetaRight"]);
        let press = key.shift == Some(true) && shifts.is_empty();
        let lift = key.shift == Some(false) && !shifts.is_empty() && !shortcut && !key.name.starts_with("Key");
        if press {
            self.key("ShiftLeft", true);
        }
        if lift {
            shifts.iter().for_each(|s| self.key(s, false));
        }
        self.key(key.name, true);
        if press {
            self.key("ShiftLeft", false);
        }
        if lift {
            shifts.iter().for_each(|s| self.key(s, true));
        }
        keys.held.insert(id, key.name);
    }

    pub fn key_up(&self, id: i64) {
        let mut keys = self.keys.lock().unwrap();
        if let Some(name) = keys.held.remove(&id) {
            // Two of the app's keys can be the same one there.
            if !keys.holds(&[name]) {
                self.key(name, false);
            }
        }
    }

    pub fn release_all_keys(&self) {
        let mut keys = self.keys.lock().unwrap();
        for (_, name) in keys.held.drain() {
            self.key(name, false);
        }
    }

    pub fn pointer(&self, x: i32, y: i32, mask: i32) {
        if self.view_only.load(Ordering::Relaxed) {
            return;
        }
        let was = std::mem::replace(&mut *self.pointer.lock().unwrap(), (x, y, mask));
        if (was.0, was.1) != (x, y) {
            let (w, h) = {
                let framebuffer = self.framebuffer.read().unwrap();
                (framebuffer.width(), framebuffer.height())
            };
            let mut event = vec![OP_MOVE];
            event.extend(absolute(x, w).to_be_bytes());
            event.extend(absolute(y, h).to_be_bytes());
            self.send(Out::Move(event));
        }
        self.buttons(was.2, mask);
    }

    pub fn pointer_relative(&self, dx: i32, dy: i32, mask: i32) {
        if self.view_only.load(Ordering::Relaxed) {
            return;
        }
        let was = std::mem::replace(&mut self.pointer.lock().unwrap().2, mask);
        let (mut dx, mut dy) = (dx, dy);
        while (dx, dy) != (0, 0) {
            let (x, y) = (dx.clamp(-127, 127), dy.clamp(-127, 127));
            self.input(OP_RELATIVE, &[0, x as i8 as u8, y as i8 as u8]);
            (dx, dy) = (dx - x, dy - y);
        }
        self.buttons(was, mask);
    }

    fn buttons(&self, was: i32, now: i32) {
        for (bit, name) in [(0x01, "left"), (0x02, "middle"), (0x04, "right"), (0x80, "up"), (0x100, "down")] {
            if (was ^ now) & bit != 0 {
                self.input(OP_BUTTON, &named(name, now & bit != 0));
            }
        }
        // Each of the wheel's four bits is a notch when it is pressed.
        for (bit, x, y) in [(0x08, 0, 1i8), (0x10, 0, -1), (0x20, 1, 0), (0x40, -1, 0)] {
            if now & !was & bit != 0 {
                self.input(OP_WHEEL, &[0, x as u8, y as u8]);
            }
        }
    }

    /// Shows another of the KVM's computers. What is held is let go first: the
    /// next computer would never see it released.
    pub fn show_port(&self, port: usize) {
        if port >= self.state.lock().unwrap().ports.len() {
            return;
        }
        self.release_all_keys();
        let held = std::mem::take(&mut self.pointer.lock().unwrap().2);
        self.buttons(held & !0x78, 0);
        self.send(Out::Port(port));
    }

    // ---- the session ---------------------------------------------------------

    fn dial(&self, config: &Config, pinned: &str) -> Result<Connection> {
        let connection = config.host.dial(&self.hangup, config.connect_timeout)?;
        // Every connection after the first has to be to the same KVM, or the
        // password would go to one nobody was asked about.
        match connection.fingerprint == pinned {
            true => Ok(connection),
            false => Err(Error::Refused("The KVM's certificate changed while connecting.".into())),
        }
    }

    fn post(&self, config: &Config, pin: &str, path: &str, token: Option<&str>, form: &[(&str, &str)]) -> Result<(u16, Value)> {
        let mut connection = self.dial(config, pin)?;
        let _held = self.hangup.hold(&connection.socket)?;
        let (status, body) = http::post(&mut connection, &config.host, path, token, form)?;
        let answer: Value = serde_json::from_slice(&body).unwrap_or_default();
        Ok((status, answer["result"].clone()))
    }

    /// Logs in, asking for the password until one is right. Returns the token.
    fn login(&self, config: &Config, pin: &str, handler: &mut dyn Handler) -> Result<String> {
        let mut user = config.user.clone();
        let mut password = config.password.clone();
        loop {
            let secret = match password.take() {
                Some(secret) => secret,
                None => {
                    let answer = handler.credentials(false).ok_or(Error::Cancelled)?;
                    if !answer.user.is_empty() {
                        user = answer.user;
                    }
                    answer.password
                }
            };
            handler.status(Some("Signing in…"));
            let name = if user.is_empty() { "admin" } else { &user };
            let form = [("user", name), ("passwd", secret.as_str()), ("expire", "0")];
            let (status, result) = self.post(config, pin, "/api/auth/login", None, &form)?;
            match status {
                200 if result["two_step_required"] == true => {
                    let step = result["two_step_token"].as_str().unwrap_or_default();
                    return self.approved(config, pin, step, handler);
                }
                200 => {
                    // With login turned off the KVM answers with no token.
                    let token = result["token"].as_str().unwrap_or_default();
                    return token_checked(token);
                }
                // 400 is a password the KVM knows is not one.
                400 | 401 | 403 => log::info!("the KVM refused the login (HTTP {status})"),
                429 => {
                    let wait = result["remaining_time"].as_f64().unwrap_or(0.0).ceil();
                    return Err(Error::Refused(match wait > 0.0 {
                        true => format!("Too many wrong passwords. Try again in {wait:.0} seconds."),
                        false => "Too many wrong passwords. Try again later.".into(),
                    }));
                }
                404 => return Err(Error::Refused("That address is not a GL.iNet KVM.".into())),
                _ => return Err(Error::Refused(format!("The KVM could not sign in (HTTP {status})."))),
            }
        }
    }

    /// Waits for a two-step login to be approved on the KVM's own screen.
    fn approved(&self, config: &Config, pin: &str, step: &str, handler: &mut dyn Handler) -> Result<String> {
        handler.status(Some("Approve this sign-in on the KVM's screen…"));
        let until = Instant::now() + APPROVAL;
        while Instant::now() < until {
            for _ in 0..4 {
                self.still_open()?;
                std::thread::sleep(POLL);
            }
            let form = [("two_step_token", step)];
            let (status, result) = self.post(config, pin, "/api/auth/two_step_complete", None, &form)?;
            match (status, result["token"].as_str()) {
                (200, Some(token)) => return token_checked(token),
                (200, None) => {}
                _ => break,
            }
        }
        Err(Error::Refused("The sign-in was not approved on the KVM.".into()))
    }

    fn still_open(&self) -> Result<()> {
        match self.closing.load(Ordering::Acquire) {
            true => Err(Error::Closed),
            false => Ok(()),
        }
    }

    fn socket(&self, config: &Config, pin: &str, path: &str, token: &str) -> Result<(Socket, std::net::TcpStream)> {
        let connection = self.dial(config, pin)?;
        let raw = connection.socket.try_clone()?;
        let _held = self.hangup.hold(&raw)?;
        let socket = Socket::open(connection, &config.host, path, token)?
            .ok_or_else(|| Error::Refused("The KVM did not accept its own login.".into()))?;
        raw.set_read_timeout(Some(POLL))?;
        Ok((socket, raw))
    }

    fn session(&self, config: &Config, handler: &mut dyn Handler) -> Result<()> {
        let first = config.host.dial(&self.hangup, config.connect_timeout)?;
        let pin = first.fingerprint.clone();
        self.info.lock().unwrap().security = first.security.clone();
        // Not kept while the question is open: the KVM would hang up on it.
        drop(first);
        if !handler.trust(&pin) {
            return Err(Error::Cancelled);
        }
        let token = self.login(config, &pin, handler)?;
        handler.status(Some("Waiting for the picture…"));

        // `stream=1` is what starts the KVM's encoder.
        let (control, control_raw) = self.socket(config, &pin, "/api/ws?stream=1", &token)?;
        let (picture, picture_raw) = self.socket(config, &pin, "/api/media/ws", &token)?;
        let _control = self.hangup.hold(&control_raw)?;
        let _picture = self.hangup.hold(&picture_raw)?;

        let (to, from) = channel();
        *self.out.lock().unwrap() = Some(to);
        let writers = (control.writer(), picture.writer());
        std::thread::scope(|scope| {
            scope.spawn(|| self.fail_with(self.watch(control)));
            scope.spawn(|| self.fail_with(self.write(config, &pin, &token, from, writers)));
            let ended = self.show(picture, handler);
            // Both threads end on this: one's socket is shut, the other's
            // queue is closed.
            self.release_all_keys();
            *self.out.lock().unwrap() = None;
            self.hangup.hang_up();
            ended
        })
    }

    fn fail_with(&self, ended: Result<()>) {
        if let Err(e) = ended {
            self.failure.lock().unwrap().get_or_insert(e);
            self.hangup.hang_up();
        }
    }

    /// The writer's thread: everything sent once the session is up.
    fn write(
        &self,
        config: &Config,
        pin: &str,
        token: &str,
        from: Receiver<Out>,
        (mut control, mut picture): (Handle, Handle),
    ) -> Result<()> {
        let put = |to: &mut Handle, event: &[u8]| {
            let frame = http::binary(event);
            self.sent.fetch_add(frame.len() as u64, Ordering::Relaxed);
            to.write_all(&frame)
        };
        let mut ping = Instant::now() + PING_EVERY;
        let mut next = None;
        loop {
            if Instant::now() >= ping {
                put(&mut control, &[OP_PING])?;
                put(&mut picture, &[OP_PING])?;
                ping = Instant::now() + PING_EVERY;
            }
            let out = match next.take() {
                Some(out) => out,
                None => match from.recv_timeout(ping.saturating_duration_since(Instant::now())) {
                    Ok(out) => out,
                    Err(RecvTimeoutError::Timeout) => continue,
                    Err(RecvTimeoutError::Disconnected) => return Ok(()),
                },
            };
            match out {
                Out::Input(event) => put(&mut control, &event)?,
                Out::Move(event) => {
                    // Behind already: only where it ends up matters.
                    next = from.try_recv().ok();
                    if !matches!(next, Some(Out::Move(_))) {
                        put(&mut control, &event)?;
                    }
                }
                Out::KeyFrame => put(&mut picture, &[OP_KEY_FRAME])?,
                Out::Port(port) => {
                    let path = format!("/api/switch/set_active?port={port}");
                    match self.post(config, pin, &path, Some(token), &[]) {
                        Ok((200, _)) => put(&mut picture, &[OP_KEY_FRAME])?,
                        Ok((status, _)) => log::warn!("the KVM did not switch to port {port} (HTTP {status})"),
                        Err(e) => log::warn!("the KVM did not switch to port {port}: {e}"),
                    }
                }
            }
        }
    }

    /// Reads one message, answering pings: `None` where there was none for
    /// [`POLL`]. An error where the far end has been silent too long.
    fn read(&self, socket: &mut Socket, heard: &mut Instant) -> Result<Option<Message>> {
        let message = socket.next()?;
        match &message {
            None if heard.elapsed() > SILENT => return Err(Error::Silent),
            None => return Ok(None),
            Some(Message::Ping(payload)) => socket.writer().write_all(&http::frame(http::PONG, payload))?,
            Some(Message::Text(t)) => {
                self.received.fetch_add(t.len() as u64, Ordering::Relaxed);
            }
            Some(Message::Binary(b)) => {
                self.received.fetch_add(b.len() as u64, Ordering::Relaxed);
            }
            Some(Message::Pong) => {}
        }
        *heard = Instant::now();
        Ok(message)
    }

    /// The state's thread.
    fn watch(&self, mut control: Socket) -> Result<()> {
        let mut heard = Instant::now();
        loop {
            if let Some(Message::Text(text)) = self.read(&mut control, &mut heard)?
                && let Ok(message) = serde_json::from_str::<Value>(&text)
            {
                self.changed(message["event_type"].as_str().unwrap_or_default(), &message["event"]);
            }
        }
    }

    /// Each event has only what changed.
    fn changed(&self, kind: &str, event: &Value) {
        match kind {
            "switch" => {
                let mut state = self.state.lock().unwrap();
                if let Some(ports) = event["model"]["ports"].as_array() {
                    state.ports = ports
                        .iter()
                        .map(|p| p["name"].as_str().unwrap_or_default().trim().to_string())
                        .collect();
                    log::info!("the KVM has {} ports", state.ports.len());
                }
                if let Some(links) = event["video"]["links"].as_array() {
                    state.links = links.iter().map(|l| l.as_bool().unwrap_or(true)).collect();
                    log::info!("video signals: {:?}", state.links);
                }
                if let Some(active) = event["summary"]["active_port"].as_u64() {
                    let active = active as usize;
                    let moved = state.active != active;
                    state.active = active;
                    if moved {
                        state.switched = Some(Instant::now());
                    }
                    drop(state);
                    log::info!("the KVM shows port {active}");
                    if moved {
                        self.send(Out::KeyFrame);
                    }
                }
            }
            "streamer" => {
                if let Some(online) = event["streamer"]["source"]["online"].as_bool() {
                    let mut state = self.state.lock().unwrap();
                    if online == (state.offline.is_some() || !state.was_online) {
                        log::info!("video input: {}", if online { "signal" } else { "no signal" });
                    }
                    // Only after a signal: a KVM that never reports one is
                    // not to blank a picture that is there.
                    state.was_online |= online;
                    state.offline = match online || !state.was_online {
                        true => None,
                        false => state.offline.or_else(|| Some(Instant::now())),
                    };
                }
            }
            "hid" => {
                if let Some(absolute) = event["mouse"]["absolute"].as_bool() {
                    self.relative.store(!absolute, Ordering::Relaxed);
                }
            }
            _ => {}
        }
    }

    /// The picture, on the session's thread.
    fn show(&self, mut picture: Socket, handler: &mut dyn Handler) -> Result<()> {
        let mut screen = Screen {
            client: self,
            back: Back::new(),
            decoder: None,
            connected: false,
            last: None,
            asked: None,
            lost: None,
        };
        let started = Instant::now();
        self.state.lock().unwrap().switched.get_or_insert(started);
        let mut heard = started;
        let mut relative = false;
        loop {
            self.still_open()?;
            let message = self.read(&mut picture, &mut heard)?;
            match message {
                Some(Message::Text(text)) => {
                    let message: Value = serde_json::from_str(&text).unwrap_or_default();
                    if message["event_type"] == "media" {
                        if message["event"]["video"]["h264"].is_null() {
                            return Err(Error::Refused("This KVM does not send H.264 video.".into()));
                        }
                        let start = json!({"event_type": "start", "event": {"type": "video", "format": "h264"}});
                        picture.writer().write_all(&http::text(&start.to_string()))?;
                    }
                }
                Some(Message::Binary(b)) if b.len() > 2 && b[0] == OP_FRAME => {
                    screen.last = Some(Instant::now());
                    screen.check(handler);
                    if screen.lost.is_none() {
                        screen.frame(b[1] != 0, &b[2..], handler);
                    }
                }
                _ => {}
            }
            if !screen.connected && started.elapsed() > PICTURE {
                log::warn!("no picture from the KVM");
                self.info.lock().unwrap().encoding = "No picture from the KVM".into();
                screen.resize(NO_PICTURE, handler);
            }
            screen.check(handler);
            if screen.connected && relative != self.is_relative() {
                relative = !relative;
                handler.pointer_mode(relative);
            }
        }
    }
}

impl runtime::Client for Client {
    type Config = Config;
    type Error = Error;
    const NAME: &'static str = "glkvm";

    fn run(&self, config: &Config, handler: &mut dyn Handler) -> Result<()> {
        let ended = self.session(config, handler);
        // A hang-up makes every thread fail; the first reason is the reason.
        if self.closing.load(Ordering::Acquire) {
            return Err(Error::Closed);
        }
        match self.failure.lock().unwrap().take() {
            Some(e) => Err(e),
            None => ended,
        }
    }

    fn close(&self) {
        self.closing.store(true, Ordering::Release);
        self.hangup.hang_up();
    }

    fn closed_on_request(error: &Error) -> bool {
        matches!(error, Error::Closed)
    }
}

/// What the picture is drawn with.
struct Screen<'a> {
    client: &'a Client,
    back: Back,
    decoder: Option<Box<dyn Decoder>>,
    connected: bool,
    /// When the last frame came.
    last: Option<Instant>,
    /// The switch after which a frame was asked for.
    asked: Option<Instant>,
    /// What is on screen in place of the picture of a computer sending none.
    lost: Option<String>,
}

impl Screen<'_> {
    fn size(&self) -> (usize, usize) {
        let framebuffer = self.client.framebuffer.read().unwrap();
        (framebuffer.width(), framebuffer.height())
    }

    fn resize(&mut self, (w, h): (usize, usize), handler: &mut dyn Handler) {
        self.client.framebuffer.write().unwrap().resize(w, h);
        self.back.resize(w, h);
        self.decoder = None;
        if self.connected {
            handler.desktop_size(w, h);
        } else {
            self.connected = true;
            handler.status(None);
            handler.connected(w, h);
        }
    }

    /// Clears the screen where the computer shown sends no picture, and says so
    /// until it does.
    fn check(&mut self, handler: &mut dyn Handler) {
        if !self.connected {
            return;
        }
        let client = self.client;
        let now = Instant::now();
        let switched = client.state.lock().unwrap().switched;
        // Once what comes is this computer's, in case one whose picture does
        // not change has nothing more to send.
        if switched != self.asked && switched.is_some_and(|at| now.duration_since(at) > SETTLED) {
            self.asked = switched;
            client.send(Out::KeyFrame);
        }
        let lost = {
            let state = client.state.lock().unwrap();
            state.no_picture(now, self.last).then(|| {
                let port = match state.ports.len() {
                    0 | 1 => String::new(),
                    _ => format!(" from Port {}", state.active + 1),
                };
                format!("No picture{port}.\nThe computer may be asleep: press a key to wake it.")
            })
        };
        if lost == self.lost {
            return;
        }
        handler.status(lost.as_deref());
        match (&self.lost, &lost) {
            (None, Some(_)) => {
                let (w, h) = self.size();
                client.framebuffer.write().unwrap().resize(w, h);
                self.back.resize(w, h);
                self.decoder = None;
                client.info.lock().unwrap().encoding = "No picture from the KVM".into();
                handler.damaged(0, 0, w, h);
                handler.frame_end();
            }
            // The decoder starts over, which takes a key frame.
            (Some(_), None) => client.send(Out::KeyFrame),
            _ => {}
        }
        self.lost = lost;
    }

    fn frame(&mut self, key: bool, data: &[u8], handler: &mut dyn Handler) {
        let client = self.client;
        if key {
            if sps::is_h265(data) {
                client.info.lock().unwrap().encoding = "H.265 (set the KVM to H.264)".into();
                return;
            }
            if let Some(size) = sps::size(data)
                && (!self.connected || self.decoder.is_none() || size != self.size())
            {
                if !self.connected || size != self.size() {
                    self.resize(size, handler);
                }
                self.decoder = client.decoders.decoder(Codec::H264, size.0, size.1);
                client.info.lock().unwrap().encoding = match self.decoder {
                    Some(_) => format!("H.264 {}×{}", size.0, size.1),
                    None => "H.264 (no decoder)".into(),
                };
            }
        }
        // Without a decoder there has been no key frame to start one from.
        let (w, h) = self.size();
        let Some(decoder) = &mut self.decoder else { return };
        self.back.begin(w, h);
        let drew = decoder.decode(data, &mut self.back.pixels, w, h, &mut self.back.changed);
        if decoder.take_key_frame_request() {
            client.send(Out::KeyFrame);
        }
        if !drew {
            return;
        }
        *client.decoder_status.lock().unwrap() = decoder.status();
        let Some((x, y, dw, dh)) = self.back.changed.bounds(w) else { return };
        if !self.back.carry(&client.framebuffer.read().unwrap()) {
            return;
        }
        if !client.framebuffer.write().unwrap().swap(&mut self.back.pixels) {
            self.back.lost();
            return;
        }
        self.back.swapped();
        handler.damaged(x, y, dw, dh);
        handler.frame_end();
    }
}

/// A token goes into a header, so it may hold nothing that ends one.
fn token_checked(token: &str) -> Result<String> {
    match token.bytes().all(|b| b.is_ascii_alphanumeric()) {
        true => Ok(token.to_string()),
        false => Err(Error::Refused("The KVM's login made no sense.".into())),
    }
}

fn named(name: &str, down: bool) -> Vec<u8> {
    let mut event = vec![down as u8];
    event.extend_from_slice(name.as_bytes());
    event
}

/// A position across `size` pixels as the KVM's signed 16 bits.
fn absolute(at: i32, size: usize) -> i16 {
    let last = (size as i64 - 1).max(1);
    ((at as i64).clamp(0, last) * 65535 / last - 32768) as i16
}

#[cfg(test)]
mod tests {
    use super::*;
    use runtime::media::video::NoDecoders;

    /// A client with its queue's far end.
    fn client() -> (Client, Receiver<Out>) {
        let client = Client::new(Arc::new(NoDecoders));
        let (to, from) = channel();
        *client.out.lock().unwrap() = Some(to);
        (client, from)
    }

    fn sent(from: &Receiver<Out>) -> Vec<String> {
        from.try_iter()
            .map(|out| match out {
                Out::Input(e) | Out::Move(e) => match e[0] {
                    OP_KEY | OP_BUTTON => {
                        format!("{}{}", if e[1] == 1 { "+" } else { "-" }, String::from_utf8_lossy(&e[2..]))
                    }
                    _ => format!("{e:?}"),
                },
                Out::KeyFrame => "key frame".into(),
                Out::Port(p) => format!("port {p}"),
            })
            .collect()
    }

    fn three_ports(client: &Client, active: usize) {
        let ports = json!([{"name": "desk-pc"}, {"name": "mac-studio"}, {"name": ""}]);
        client.changed("switch", &json!({"model": {"ports": ports}, "summary": {"active_port": active}}));
    }

    #[test]
    fn the_shortcut_key_follows_the_computer() {
        let (client, from) = client();
        three_ports(&client, 0);
        client.key_down(SHORTCUT, 1);
        client.key_up(1);
        client.changed("switch", &json!({"summary": {"active_port": 1}}));
        client.key_down(SHORTCUT, 1);
        client.key_up(1);
        assert_eq!(sent(&from), ["+ControlLeft", "-ControlLeft", "key frame", "+MetaLeft", "-MetaLeft"]);

        client.key_down(LANGUAGE, 1);
        client.key_up(1);
        assert_eq!(sent(&from), ["+ControlLeft", "+Space", "-Space", "-ControlLeft"]);
        client.changed("switch", &json!({"summary": {"active_port": 0}}));
        client.key_down(LANGUAGE, 1);
        client.key_up(1);
        assert_eq!(sent(&from), ["key frame", "+AltLeft", "+Backquote", "-Backquote", "-AltLeft"]);
        client.changed("switch", &json!({"summary": {"active_port": 1}}));
        sent(&from);

        client.set_macs("1, 3");
        client.key_down(SHORTCUT, 1);
        assert_eq!(sent(&from), ["+ControlLeft"], "the option overrides the name");
    }

    #[test]
    fn a_computer_without_a_picture() {
        let (client, _from) = client();
        three_ports(&client, 0);
        let online = |on: bool| client.changed("streamer", &json!({"streamer": {"source": {"online": on}}}));
        let missing = |after: u64, last| {
            let state = client.state.lock().unwrap();
            state.no_picture(Instant::now() + Duration::from_secs(after), last)
        };
        let before = Some(Instant::now());
        online(false);
        assert!(!missing(60, None), "it never had a signal to lose");
        online(true);
        online(false);
        assert!(!missing(1, None));
        assert!(missing(4, None));
        client.changed("streamer", &json!({"streamer": null}));
        assert!(missing(4, None), "an event without it changes nothing");
        online(true);
        assert!(!missing(60, None));

        client.changed("switch", &json!({"summary": {"active_port": 1}}));
        let after = Some(Instant::now());
        assert!(!missing(4, before));
        assert!(missing(6, before));
        assert!(missing(6, after), "the last computer's, on its way");
        let later = after.map(|at| at + Duration::from_secs(2));
        assert!(!missing(6, later));
    }

    #[test]
    fn ports_without_a_signal() {
        let (client, _from) = client();
        three_ports(&client, 0);
        assert!(!client.without_signal(2), "not said");
        client.changed("switch", &json!({"video": {"links": [false, false, false]}}));
        assert!(!client.without_signal(2), "not believed");
        client.changed("switch", &json!({"video": {"links": [true, true, false]}}));
        assert!(client.without_signal(2) && !client.without_signal(0));
    }

    #[test]
    fn a_character_gets_the_shift_it_needs() {
        let (client, from) = client();
        client.key_down('A' as u32, 1);
        client.key_up(1);
        assert_eq!(sent(&from), ["+ShiftLeft", "+KeyA", "-ShiftLeft", "-KeyA"]);

        client.set_layout(Layout::Jis);
        client.key_down(0xffe1, 1);
        client.key_down('@' as u32, 2);
        assert_eq!(sent(&from), ["+ShiftLeft", "-ShiftLeft", "+BracketLeft", "+ShiftLeft"]);
    }

    #[test]
    fn switching_lets_everything_go_first() {
        let (client, from) = client();
        three_ports(&client, 0);
        client.key_down('a' as u32, 1);
        client.pointer(0, 0, 1);
        sent(&from);
        client.show_port(2);
        assert_eq!(sent(&from), ["-KeyA", "-left", "port 2"]);
        client.show_port(3);
        assert!(sent(&from).is_empty(), "there is no fourth");
    }

    #[test]
    fn the_wheel_is_a_notch_on_the_press() {
        let (client, from) = client();
        client.pointer(0, 0, 0x10);
        client.pointer(0, 0, 0);
        client.pointer(0, 0, 0x08);
        assert_eq!(sent(&from), ["[5, 0, 0, 255]", "[5, 0, 0, 1]"]);
    }

    #[test]
    fn positions_reach_both_edges() {
        assert_eq!(absolute(0, 1920), -32768);
        assert_eq!(absolute(1919, 1920), 32767);
        assert_eq!(absolute(5000, 1920), 32767);
        assert_eq!(absolute(3, 0), 32767);
    }

    #[test]
    fn view_only_sends_nothing() {
        let (client, from) = client();
        client.set_view_only(true);
        client.key_down('a' as u32, 1);
        client.pointer(5, 5, 1);
        client.pointer_relative(5, 5, 1);
        assert!(sent(&from).is_empty());
    }
}

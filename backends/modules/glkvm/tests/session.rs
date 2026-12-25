// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

//! Whole sessions against a stand-in for the KVM (`fake_kvm.py`).

use remotedesktop_glkvm::http::Host;
use remotedesktop_glkvm::{Client, Config, Error, SHORTCUT};
use runtime::media::video::{Changes, Codec, Decoder, Decoders};
use runtime::{Credentials, Handler};
use std::io::{BufRead, BufReader};
use std::process::{Child, Command, Stdio};
use std::sync::Arc;
use std::sync::mpsc::{Receiver, Sender, channel};
use std::time::Duration;

const LONG: Duration = Duration::from_secs(20);

struct Kvm {
    process: Child,
    lines: Receiver<String>,
    port: u16,
}

impl Kvm {
    fn start() -> Kvm {
        let mut process = Command::new("python3")
            .arg(concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fake_kvm.py"))
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let out = BufReader::new(process.stdout.take().unwrap());
        let (to, lines) = channel();
        std::thread::spawn(move || out.lines().map_while(Result::ok).try_for_each(|l| to.send(l)));
        let port = lines.recv_timeout(LONG).unwrap().parse().unwrap();
        Kvm { process, lines, port }
    }

    /// The next things it was sent, which have to be these.
    fn expect(&self, lines: &[&str]) {
        for line in lines {
            assert_eq!(self.lines.recv_timeout(LONG).as_deref(), Ok(*line));
        }
    }
}

impl Drop for Kvm {
    fn drop(&mut self) {
        let _ = self.process.kill();
        let _ = self.process.wait();
    }
}

/// Paints the whole picture with the frame's length.
struct Paint;

impl Decoder for Paint {
    fn decode(&mut self, data: &[u8], out: &mut [u32], w: usize, h: usize, changed: &mut Changes) -> bool {
        out.fill(data.len() as u32);
        changed.all(w, h);
        true
    }
}

impl Decoders for Paint {
    fn decodable(&self, codec: Codec) -> bool {
        codec == Codec::H264
    }

    fn decoder(&self, _: Codec, _: usize, _: usize) -> Option<Box<dyn Decoder>> {
        Some(Box::new(Paint))
    }
}

struct App {
    events: Sender<String>,
    trusts: bool,
    passwords: Vec<&'static str>,
}

impl Handler for App {
    fn connected(&mut self, w: usize, h: usize) {
        let _ = self.events.send(format!("connected {w}x{h}"));
    }
    fn desktop_size(&mut self, w: usize, h: usize) {
        let _ = self.events.send(format!("size {w}x{h}"));
    }
    fn damaged(&mut self, _: usize, _: usize, w: usize, h: usize) {
        let _ = self.events.send(format!("damaged {w}x{h}"));
    }
    fn frame_end(&mut self) {}
    fn status(&mut self, text: Option<&str>) {
        let _ = self.events.send(format!("status {}", text.unwrap_or("none").lines().next().unwrap()));
    }
    fn cursor(&mut self, _: &[u32], _: usize, _: usize, _: i32, _: i32) {}
    fn clipboard(&mut self, _: &str) {}
    fn credentials(&mut self, _: bool) -> Option<Credentials> {
        Some(Credentials {
            password: self.passwords.pop()?.to_string(),
            ..Credentials::default()
        })
    }
    fn trust(&mut self, fingerprint: &str) -> bool {
        assert_eq!(fingerprint.len(), 32 * 3 - 1);
        self.trusts
    }
}

fn config(kvm: &Kvm) -> Config {
    Config {
        host: Host::parse(&format!("https://127.0.0.1:{}/", kvm.port)).unwrap(),
        user: String::new(),
        password: None,
        connect_timeout: LONG,
    }
}

#[test]
fn a_session_from_the_login_to_another_computer() {
    let kvm = Kvm::start();
    let client = Arc::new(Client::new(Arc::new(Paint)));
    let (events, seen) = channel();
    let wait = |what: &str| {
        while seen.recv_timeout(LONG).unwrap_or_else(|_| panic!("no {what}")) != what {}
    };
    let session = {
        let (client, config) = (Arc::clone(&client), config(&kvm));
        let mut app = App { events, trusts: true, passwords: vec!["p&ss w+rd", "wrong"] };
        std::thread::spawn(move || runtime::Client::run(&*client, &config, &mut app))
    };

    wait("connected 1920x1080");
    // The key frame and the one after it.
    wait("damaged 1920x1080");
    wait("damaged 1920x1080");
    let mut lines: Vec<String> = (0..4).map(|_| kvm.lines.recv_timeout(LONG).unwrap()).collect();
    lines[2..].sort();
    assert_eq!(lines, ["login wrong", "login right", "pong there?", "start"]);
    let (_, _, words) = client.framebuffer().read().unwrap().thumbnail(1000).unwrap();
    assert_eq!(words[0], 5 + 50, "the last frame is the one on screen");

    assert_eq!(client.ports(), (["desk-pc", "mac-studio", "work-pc", "asleep"].map(String::from).to_vec(), 0));
    client.key_down(SHORTCUT, 1);
    client.key_down('c' as u32, 2);
    client.key_up(2);
    client.key_up(1);
    kvm.expect(&["key ControlLeft down", "key KeyC down", "key KeyC up", "key ControlLeft up"]);
    client.pointer(1919, 0, 0x01);
    client.pointer(1919, 0, 0x10);
    kvm.expect(&["move 32767 -32768", "button left down", "button left up", "wheel 0 -1"]);

    client.show_port(1);
    wait("size 2560x1440");
    kvm.expect(&["port 1"]);
    assert_eq!(client.ports().1, 1);
    client.key_down(SHORTCUT, 1);
    kvm.expect(&["key MetaLeft down"]);

    // Nothing comes from this one: the last computer's picture goes, and what
    // is typed still reaches it.
    assert!(client.without_signal(3) && !client.without_signal(1));
    client.show_port(3);
    kvm.expect(&["key MetaLeft up", "port 3"]);
    wait("status No picture from Port 4.");
    wait("damaged 2560x1440");
    let (_, _, words) = client.framebuffer().read().unwrap().thumbnail(1000).unwrap();
    assert_eq!(words[0], 0xff00_0000);
    client.key_down('a' as u32, 3);
    client.key_up(3);
    kvm.expect(&["key KeyA down", "key KeyA up"]);
    client.show_port(0);
    kvm.expect(&["port 0"]);
    wait("status none");
    wait("size 1920x1080");

    runtime::Client::close(&*client);
    assert!(matches!(session.join().unwrap(), Err(Error::Closed)));
}

#[test]
fn a_kvm_that_is_not_trusted_is_sent_no_password() {
    let kvm = Kvm::start();
    let client = Client::new(Arc::new(Paint));
    let mut app = App { events: channel().0, trusts: false, passwords: vec!["p&ss w+rd"] };
    let ended = runtime::Client::run(&client, &config(&kvm), &mut app);
    assert!(matches!(ended, Err(Error::Cancelled)));
    assert_eq!(app.passwords.len(), 1);
    assert!(kvm.lines.try_recv().is_err());
}

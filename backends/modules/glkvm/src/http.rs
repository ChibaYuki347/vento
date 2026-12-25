// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

//! What of HTTP and WebSocket (RFC 6455) this needs, over the shared pinned
//! TLS stream: one request per connection, and a client's half of a socket.

use crate::error::{Error, Result};
use base64::Engine as _;
use ring::rand::{SecureRandom, SystemRandom};
use runtime::Hangup;
use runtime::tls::pinning;
use runtime::tls::stream::Handle;
use rustls::ClientConnection;
use std::io::{self, Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::Arc;
use std::time::Duration;

/// The largest message or answer taken. A key frame of a 4K screen is well
/// under it.
const MAX_MESSAGE: usize = 32 << 20;

/// How long a request may go without an answer.
const ANSWER: Duration = Duration::from_secs(15);

/// One TLS connection to the KVM.
pub struct Connection {
    pub handle: Handle,
    pub socket: TcpStream,
    pub fingerprint: String,
    pub security: String,
}

/// Where the KVM is.
#[derive(Clone)]
pub struct Host {
    pub name: String,
    pub port: u16,
}

impl Host {
    /// An address as typed, or as copied out of the browser.
    pub fn parse(address: &str) -> std::result::Result<Host, String> {
        let address = address.trim();
        let address = address.strip_prefix("https://").unwrap_or(address);
        let address = address.split('/').next().unwrap_or_default();
        let (name, port) = runtime::address::split(address, 443, runtime::address::Ports::Plain)?;
        Ok(Host { name, port })
    }

    /// For a `Host` header.
    fn header(&self) -> String {
        match self.name.contains(':') {
            true => format!("[{}]:{}", self.name, self.port),
            false => format!("{}:{}", self.name, self.port),
        }
    }

    pub fn dial(&self, hangup: &Hangup, timeout: Duration) -> Result<Connection> {
        let mut last = None;
        for addr in (self.name.as_str(), self.port).to_socket_addrs()? {
            match hangup.dial(addr, timeout) {
                Ok(socket) => return self.secure(hangup, socket),
                Err(e) => last = Some(e),
            }
        }
        Err(last.unwrap_or_else(|| io::ErrorKind::NotFound.into()).into())
    }

    fn secure(&self, hangup: &Hangup, socket: TcpStream) -> Result<Connection> {
        let _held = hangup.hold(&socket)?;
        socket.set_nodelay(true)?;
        socket.set_read_timeout(Some(ANSWER))?;
        socket.set_write_timeout(Some(ANSWER))?;
        let tls = |e: rustls::Error| Error::Refused(format!("TLS: {e}"));
        let (config, verifier) = pinning::client_config().map_err(tls)?;
        let mut conn =
            ClientConnection::new(Arc::new(config), pinning::server_name(&self.name)).map_err(tls)?;
        conn.complete_io(&mut socket.try_clone()?)?;
        Ok(Connection {
            fingerprint: verifier
                .fingerprint()
                .ok_or_else(|| Error::Refused("The KVM sent no certificate.".into()))?,
            security: pinning::describe(conn.protocol_version(), conn.negotiated_cipher_suite()),
            handle: Handle::new(conn, &socket)?,
            socket,
        })
    }
}

/// `POST path` with a form as its body: the status and the answer's body.
/// HTTP/1.0, so that the answer is never chunked.
pub fn post(
    connection: &mut Connection,
    host: &Host,
    path: &str,
    cookie: Option<&str>,
    form: &[(&str, &str)],
) -> Result<(u16, Vec<u8>)> {
    let body = form
        .iter()
        .map(|(k, v)| format!("{k}={}", escape(v)))
        .collect::<Vec<_>>()
        .join("&");
    let cookie = cookie.map(|t| format!("Cookie: auth_token={t}\r\n")).unwrap_or_default();
    let request = format!(
        "POST {path} HTTP/1.0\r\nHost: {}\r\nUser-Agent: Vento\r\n{cookie}\
         Content-Type: application/x-www-form-urlencoded\r\nContent-Length: {}\r\n\r\n{body}",
        host.header(),
        body.len()
    );
    connection.handle.write_all(request.as_bytes())?;
    let mut answer = Vec::new();
    let (status, head, length) = read_head(&mut connection.handle, &mut answer)?;
    let mut chunk = [0u8; 4096];
    while length.is_none_or(|n| answer.len() < head + n) && answer.len() < MAX_MESSAGE {
        match connection.handle.read(&mut chunk)? {
            0 => break,
            n => answer.extend_from_slice(&chunk[..n]),
        }
    }
    Ok((status, answer.split_off(head)))
}

/// Reads up to the end of an answer's head: its status, the head's length,
/// and the body's if it says.
fn read_head(from: &mut Handle, into: &mut Vec<u8>) -> Result<(u16, usize, Option<usize>)> {
    let mut chunk = [0u8; 4096];
    loop {
        if let Some(at) = into.windows(4).position(|w| w == b"\r\n\r\n") {
            let head = String::from_utf8_lossy(&into[..at]);
            let mut lines = head.split("\r\n");
            let status = lines
                .next()
                .and_then(|l| l.split(' ').nth(1))
                .and_then(|s| s.parse().ok())
                .ok_or_else(|| Error::Refused("That address is not a GL.iNet KVM.".into()))?;
            let length = lines
                .filter_map(|l| l.split_once(':'))
                .find(|(k, _)| k.eq_ignore_ascii_case("content-length"))
                .and_then(|(_, v)| v.trim().parse().ok());
            return Ok((status, at + 4, length));
        }
        if into.len() > 64 * 1024 {
            return Err(Error::Refused("That address is not a GL.iNet KVM.".into()));
        }
        match from.read(&mut chunk)? {
            0 => return Err(io::Error::from(io::ErrorKind::UnexpectedEof).into()),
            n => into.extend_from_slice(&chunk[..n]),
        }
    }
}

fn escape(text: &str) -> String {
    text.bytes()
        .map(|b| match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'-' | b'.' | b'_' | b'~' => (b as char).to_string(),
            _ => format!("%{b:02X}"),
        })
        .collect()
}

#[derive(Debug, PartialEq, Eq)]
pub enum Message {
    Text(String),
    Binary(Vec<u8>),
    /// To be answered with a pong of the same bytes.
    Ping(Vec<u8>),
    Pong,
}

const TEXT: u8 = 1;
const BINARY: u8 = 2;
const CLOSE: u8 = 8;
const PING: u8 = 9;
pub const PONG: u8 = 10;

/// The reading half of a WebSocket. What has arrived of a message stays here
/// across a read that times out.
pub struct Socket {
    handle: Handle,
    buffer: Vec<u8>,
    chunk: Vec<u8>,
    message: Vec<u8>,
    kind: u8,
}

impl Socket {
    /// Turns a connection into a WebSocket at `path`. `Ok(None)` is a refusal
    /// of the token.
    pub fn open(mut connection: Connection, host: &Host, path: &str, token: &str) -> Result<Option<Socket>> {
        let mut key = [0u8; 16];
        random(&mut key);
        let request = format!(
            "GET {path} HTTP/1.1\r\nHost: {}\r\nUser-Agent: Vento\r\nCookie: auth_token={token}\r\n\
             Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n\
             Sec-WebSocket-Key: {}\r\n\r\n",
            host.header(),
            base64::engine::general_purpose::STANDARD.encode(key)
        );
        connection.handle.write_all(request.as_bytes())?;
        let mut buffer = Vec::new();
        match read_head(&mut connection.handle, &mut buffer)? {
            (101, head, _) => {
                buffer.drain(..head);
                Ok(Some(Socket {
                    handle: connection.handle,
                    buffer,
                    chunk: vec![0; 64 * 1024],
                    message: Vec::new(),
                    kind: 0,
                }))
            }
            (401 | 403, ..) => Ok(None),
            (status, ..) => Err(Error::Refused(format!(
                "This KVM's firmware has no {path} (HTTP {status}). Try updating it."
            ))),
        }
    }

    /// The writing half, for another thread: write whole [`frame`]s.
    pub fn writer(&self) -> Handle {
        self.handle.clone_handle()
    }

    /// The next message, or `None` if the socket's read timeout passed first.
    pub fn next(&mut self) -> io::Result<Option<Message>> {
        loop {
            while let Some((last, op, payload)) = take_frame(&mut self.buffer)? {
                match op {
                    PING => return Ok(Some(Message::Ping(payload))),
                    PONG => return Ok(Some(Message::Pong)),
                    CLOSE => return Err(io::ErrorKind::UnexpectedEof.into()),
                    0 => self.message.extend_from_slice(&payload),
                    _ => {
                        self.kind = op;
                        self.message = payload;
                    }
                }
                if self.message.len() > MAX_MESSAGE {
                    return Err(io::ErrorKind::InvalidData.into());
                }
                if last {
                    let message = std::mem::take(&mut self.message);
                    match self.kind {
                        TEXT => return Ok(Some(Message::Text(String::from_utf8_lossy(&message).into_owned()))),
                        BINARY => return Ok(Some(Message::Binary(message))),
                        _ => {}
                    }
                }
            }
            match self.handle.read(&mut self.chunk) {
                Ok(0) => return Err(io::ErrorKind::UnexpectedEof.into()),
                Ok(n) => self.buffer.extend_from_slice(&self.chunk[..n]),
                Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {
                    return Ok(None);
                }
                Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
                Err(e) => return Err(e),
            }
        }
    }
}

/// Takes one whole frame off the front: whether it ends its message, its
/// opcode and its payload.
fn take_frame(buffer: &mut Vec<u8>) -> io::Result<Option<(bool, u8, Vec<u8>)>> {
    let &[first, second, ref rest @ ..] = buffer.as_slice() else {
        return Ok(None);
    };
    // Reserved bits are extensions, which were not asked for; a server masks
    // nothing.
    if first & 0x70 != 0 || second & 0x80 != 0 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let extra = match second {
        126 => 2,
        127 => 8,
        _ => 0,
    };
    if rest.len() < extra {
        return Ok(None);
    }
    let length = match extra {
        0 => second as u64,
        _ => rest[..extra].iter().fold(0, |n, &b| n << 8 | b as u64),
    };
    if length > MAX_MESSAGE as u64 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let (start, length) = (2 + extra, length as usize);
    if buffer.len() < start + length {
        return Ok(None);
    }
    let payload = buffer[start..start + length].to_vec();
    buffer.drain(..start + length);
    Ok(Some((first & 0x80 != 0, first & 0x0f, payload)))
}

pub fn text(payload: &str) -> Vec<u8> {
    frame(TEXT, payload.as_bytes())
}

pub fn binary(payload: &[u8]) -> Vec<u8> {
    frame(BINARY, payload)
}

/// A whole message as a client sends one, masked.
pub fn frame(op: u8, payload: &[u8]) -> Vec<u8> {
    let mut out = vec![0x80 | op];
    match payload.len() {
        n @ 0..=125 => out.push(0x80 | n as u8),
        n @ 126..=0xffff => {
            out.push(0x80 | 126);
            out.extend((n as u16).to_be_bytes());
        }
        n => {
            out.push(0x80 | 127);
            out.extend((n as u64).to_be_bytes());
        }
    }
    let mut mask = [0u8; 4];
    random(&mut mask);
    out.extend(mask);
    out.extend(payload.iter().zip(mask.iter().cycle()).map(|(b, m)| b ^ m));
    out
}

/// A mask or key that is not random is only less obscure, inside TLS.
fn random(into: &mut [u8]) {
    let _ = SystemRandom::new().fill(into);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_address_is_a_host_or_what_the_browser_shows() {
        for (address, name, port) in [
            ("glkvm", "glkvm", 443),
            ("https://glkvm/#/kvm", "glkvm", 443),
            (" 100.64.0.1:8443 ", "100.64.0.1", 8443),
            ("[fd7a::1]", "fd7a::1", 443),
        ] {
            let host = Host::parse(address).unwrap();
            assert_eq!((host.name.as_str(), host.port), (name, port), "{address}");
        }
        assert!(Host::parse("").is_err());
    }

    #[test]
    fn a_password_survives_a_form() {
        assert_eq!(escape("a b&c=1+é"), "a%20b%26c%3D1%2B%C3%A9");
    }

    #[test]
    fn a_frame_is_taken_only_once_it_is_whole() {
        let mut whole = vec![0x82, 126, 0x01, 0x00];
        whole.extend([7; 256]);
        let mut buffer = Vec::new();
        for &b in &whole[..whole.len() - 1] {
            buffer.push(b);
            assert_eq!(take_frame(&mut buffer).unwrap(), None);
        }
        buffer.extend([7, 0x89]);
        assert_eq!(take_frame(&mut buffer).unwrap(), Some((true, BINARY, vec![7; 256])));
        assert_eq!(buffer, [0x89], "the next frame's start is kept");
        assert!(take_frame(&mut vec![0x82, 127, 255, 255, 255, 255, 0, 0, 0, 0]).is_err());
    }

    #[test]
    fn a_sent_frame_is_masked() {
        let out = frame(BINARY, &[1, 2, 3]);
        assert_eq!(out[..2], [0x82, 0x83]);
        let unmasked: Vec<u8> = (0..3).map(|i| out[6 + i] ^ out[2 + i]).collect();
        assert_eq!(unmasked, [1, 2, 3]);
        assert_eq!(frame(BINARY, &[0; 300])[1..4], [0xfe, 1, 44]);
    }
}

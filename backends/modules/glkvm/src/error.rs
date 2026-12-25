// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

//! Why a session ended, as the message the app shows.

use std::fmt;
use std::io;

#[derive(Debug)]
pub enum Error {
    Io(io::Error),
    /// Refused or impossible, in words for the user.
    Refused(String),
    Cancelled,
    /// Nothing arrived for long enough that the connection must be gone.
    Silent,
    /// `Client::close` was called.
    Closed,
}

pub type Result<T> = std::result::Result<T, Error>;

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Io(e) => match e.kind() {
                io::ErrorKind::ConnectionRefused => write!(f, "Nothing is listening at that address."),
                io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock => write!(f, "The connection timed out."),
                io::ErrorKind::UnexpectedEof => write!(f, "The KVM closed the connection."),
                _ => write!(f, "{e}"),
            },
            Error::Refused(why) => write!(f, "{why}"),
            Error::Cancelled => write!(f, "Cancelled."),
            Error::Silent => write!(f, "The connection stopped responding."),
            Error::Closed => write!(f, "Disconnected"),
        }
    }
}

impl From<io::Error> for Error {
    fn from(e: io::Error) -> Error {
        Error::Io(e)
    }
}

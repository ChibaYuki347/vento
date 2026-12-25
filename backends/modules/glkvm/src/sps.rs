// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

//! The picture's size, from an H.264 stream's sequence parameter set (ITU-T
//! H.264 7.3.2.1.1): the KVM sends frames and never says how large they are.

/// The size of the picture a key frame starts, if it says.
pub fn size(frame: &[u8]) -> Option<(usize, usize)> {
    parse(nal_units(frame).find(|nal| nal[0] & 0x1f == 7)?)
}

/// Whether a key frame is H.265, which starts with a video parameter set.
pub fn is_h265(frame: &[u8]) -> bool {
    nal_units(frame).next().is_some_and(|nal| nal[0] == 0x40)
}

/// The NAL units of an Annex B stream. Each may end in the zeros before the
/// next start code, which a parameter set's reader never reaches.
fn nal_units(stream: &[u8]) -> impl Iterator<Item = &[u8]> {
    let starts: Vec<usize> = (0..stream.len().saturating_sub(3))
        .filter(|&i| stream[i..i + 3] == [0, 0, 1])
        .map(|i| i + 3)
        .collect();
    let ends: Vec<usize> = starts.iter().skip(1).map(|s| s - 3).chain([stream.len()]).collect();
    starts.into_iter().zip(ends).map(move |(a, b)| &stream[a..b]).filter(|nal| !nal.is_empty())
}

struct Bits {
    bytes: Vec<u8>,
    at: usize,
}

impl Bits {
    fn bit(&mut self) -> Option<u32> {
        let byte = *self.bytes.get(self.at / 8)?;
        let bit = byte >> (7 - self.at % 8) & 1;
        self.at += 1;
        Some(bit.into())
    }

    fn bits(&mut self, n: u32) -> Option<u32> {
        (0..n).try_fold(0, |v, _| Some(v << 1 | self.bit()?))
    }

    /// An unsigned Exp-Golomb code.
    fn ue(&mut self) -> Option<u32> {
        let mut zeros = 0;
        while self.bit()? == 0 {
            zeros += 1;
            if zeros > 31 {
                return None;
            }
        }
        Some((1u32 << zeros) - 1 + self.bits(zeros)?)
    }

    fn se(&mut self) -> Option<i32> {
        let v = self.ue()? as i64;
        Some((if v & 1 == 1 { (v + 1) / 2 } else { -(v / 2) }) as i32)
    }
}

fn parse(nal: &[u8]) -> Option<(usize, usize)> {
    // Without the emulation prevention bytes: 00 00 03 is 00 00.
    let mut bytes = Vec::with_capacity(nal.len());
    let mut zeros = 0;
    for &b in &nal[1..] {
        if zeros >= 2 && b == 3 {
            zeros = 0;
            continue;
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        bytes.push(b);
    }
    let mut r = Bits { bytes, at: 0 };
    let profile = r.bits(8)?;
    r.bits(16)?; // constraints, level
    r.ue()?; // id
    let mut chroma = 1;
    let mut separate = 0;
    if [100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135].contains(&profile) {
        chroma = r.ue()?;
        if chroma == 3 {
            separate = r.bit()?;
        }
        r.ue()?;
        r.ue()?;
        r.bit()?;
        if r.bit()? == 1 {
            for i in 0..if chroma == 3 { 12 } else { 8 } {
                if r.bit()? == 1 {
                    let (mut last, mut next) = (8i32, 8i32);
                    for _ in 0..if i < 6 { 16 } else { 64 } {
                        if next != 0 {
                            next = last.wrapping_add(r.se()?) & 0xff;
                        }
                        if next != 0 {
                            last = next;
                        }
                    }
                }
            }
        }
    }
    r.ue()?; // frame number
    match r.ue()? {
        0 => {
            r.ue()?;
        }
        1 => {
            r.bit()?;
            r.se()?;
            r.se()?;
            for _ in 0..r.ue()?.min(255) {
                r.se()?;
            }
        }
        _ => {}
    }
    r.ue()?; // reference frames
    r.bit()?;
    let width = (r.ue()?.checked_add(1)?).checked_mul(16)?;
    let map_units = r.ue()?.checked_add(1)?;
    let frame_only = r.bit()?;
    let height = map_units.checked_mul(16 * (2 - frame_only))?;
    if frame_only == 0 {
        r.bit()?;
    }
    r.bit()?;
    let (mut cx, mut cy) = (0u32, 0u32);
    if r.bit()? == 1 {
        let (left, right, top, bottom) = (r.ue()?, r.ue()?, r.ue()?, r.ue()?);
        let format = if separate == 1 { 0 } else { chroma };
        let ux = if format == 1 || format == 2 { 2 } else { 1 };
        let uy = (if format == 1 { 2 } else { 1 }) * (2 - frame_only);
        cx = left.checked_add(right)?.checked_mul(ux)?;
        cy = top.checked_add(bottom)?.checked_mul(uy)?;
    }
    let (w, h) = (width.checked_sub(cx)?, height.checked_sub(cy)?);
    ((1..=8192).contains(&w) && (1..=8192).contains(&h)).then_some((w as usize, h as usize))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame(hex: &str) -> Vec<u8> {
        let mut out = vec![0, 0, 0, 1];
        out.extend((0..hex.len()).step_by(2).map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap()));
        out.extend([0, 0, 0, 1, 0x65, 0x88]);
        out
    }

    /// Made by x264, in the three profiles.
    #[test]
    fn the_size_is_the_one_encoded() {
        for (hex, size) in [
            ("6742c028d900780227e5c044000003000400000300283c60c920", (1920, 1080)),
            ("67640032acd9402800b5b0110000030001000003000a0f183196", (2560, 1440)),
            ("674d4020eca02b030f3780880000030008000003005078c18cb0", (1366, 768)),
        ] {
            assert_eq!(super::size(&frame(hex)), Some(size), "{hex}");
        }
    }

    #[test]
    fn a_frame_that_does_not_say_has_no_size() {
        assert_eq!(size(&[0, 0, 0, 1, 0x65, 0x88, 0x80]), None);
        assert_eq!(size(&frame("6742c0")), None, "cut short");
        assert_eq!(size(&[]), None);
    }

    #[test]
    fn h265_is_told_from_h264() {
        assert!(is_h265(&[0, 0, 0, 1, 0x40, 0x01, 0x0c]));
        assert!(!is_h265(&frame("6742c028")));
    }
}

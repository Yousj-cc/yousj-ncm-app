//! Frame iteration over a raw AATF elementary stream.
//!
//! Appendix A gives no explicit frame length for codec id 2 (the av3a
//! neural codec): `raw_frame_length` exists only for codec ids 0 and 1.
//! A demuxer therefore has to derive the length. This module derives it
//! from the resolved bitrate and sampling rate
//! ([`FrameHeader::estimated_frame_len`]) and then *verifies* the result:
//! the derived end must be either the end of the stream or the start of
//! another valid syncword. Blind syncword scanning is not viable on its
//! own — on the reference file the 12-bit sync pattern occurs tens of
//! thousands of times inside frame payloads.
//!
//! For codec ids 0/1 the stored `raw_frame_length` is tried first as a
//! total frame length in bytes, then as a payload length; whichever
//! lands on a valid next frame (or the end of stream) wins. Its exact
//! unit could not be confirmed from the local standard copy, so the
//! verification step is what makes this safe rather than a guess.

use crate::bitreader::{BitReader, DemuxError};
use crate::header::{parse_frame_header, FrameHeader, SYNCWORD};

/// One demuxed frame: its header plus borrowed views of its bytes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame<'a> {
    /// Byte offset of the frame start within the stream.
    pub offset: usize,
    pub header: FrameHeader,
    /// The whole frame, header included.
    pub data: &'a [u8],
    /// The raw data block after header + byte alignment.
    pub payload: &'a [u8],
}

impl Frame<'_> {
    pub fn len(&self) -> usize {
        self.data.len()
    }

    pub fn is_empty(&self) -> bool {
        self.data.is_empty()
    }
}

/// Iterator over the frames of an elementary stream. Yields one
/// `Err` and then stops if a frame cannot be delimited, so callers can
/// report exactly where parsing broke down.
#[derive(Debug)]
pub struct FrameIter<'a> {
    data: &'a [u8],
    pos: usize,
    finished: bool,
}

impl<'a> FrameIter<'a> {
    pub fn new(data: &'a [u8]) -> Self {
        FrameIter {
            data,
            pos: 0,
            finished: false,
        }
    }

    /// Byte offset the iterator will read next.
    pub fn position(&self) -> usize {
        self.pos
    }

    fn candidate_lengths(&self, header: &FrameHeader) -> Vec<usize> {
        let mut out: Vec<usize> = Vec::new();
        let mut push = |len: usize| {
            if len > header.payload_byte_offset && !out.contains(&len) {
                out.push(len);
            }
        };
        match header.audio_codec_id {
            2 => {
                if let Some(est) = header.estimated_frame_len() {
                    // Exact estimate first, then a small window in case a
                    // future encoder rounds the same way differently.
                    // Every candidate still has to land on a valid next
                    // syncword (or EOF) to be accepted.
                    push(est);
                    for delta in [1usize, 2] {
                        push(est + delta);
                        if est > delta {
                            push(est - delta);
                        }
                    }
                }
            }
            _ => {
                if let Some(raw) = header.raw_frame_length {
                    push(raw as usize);
                    push(raw as usize + header.payload_byte_offset);
                }
            }
        }
        out
    }

    fn lands_on_next_frame(&self, end: usize) -> bool {
        if end == self.data.len() {
            return true;
        }
        if end > self.data.len() {
            return false;
        }
        // Next frame must start with the syncword and a defined codec id.
        let mut reader = BitReader::at_bit(self.data, end * 8);
        match (reader.read_bits(12), reader.read_bits(4)) {
            (Ok(sync), Ok(codec)) => sync as u16 == SYNCWORD && codec < 3,
            _ => false,
        }
    }
}

impl<'a> Iterator for FrameIter<'a> {
    type Item = Result<Frame<'a>, DemuxError>;

    fn next(&mut self) -> Option<Self::Item> {
        if self.finished || self.pos >= self.data.len() {
            return None;
        }
        let start = self.pos;
        let mut reader = BitReader::at_bit(self.data, start * 8);
        let header = match parse_frame_header(&mut reader) {
            Ok(h) => h,
            Err(e) => {
                self.finished = true;
                return Some(Err(e));
            }
        };

        let remaining = self.data.len() - start;
        let candidates = self.candidate_lengths(&header);
        let chosen = candidates
            .iter()
            .copied()
            .find(|&len| len <= remaining && self.lands_on_next_frame(start + len));

        match chosen {
            Some(len) => {
                self.pos = start + len;
                let data = &self.data[start..start + len];
                let payload = &data[header.payload_byte_offset..];
                Some(Ok(Frame {
                    offset: start,
                    header,
                    data,
                    payload,
                }))
            }
            None => {
                self.finished = true;
                Some(Err(DemuxError::BadFrameLength {
                    byte_pos: start,
                    frame_len: candidates.first().copied().unwrap_or(0),
                    remaining,
                }))
            }
        }
    }
}

/// Find the next byte-aligned offset at or after `from` where a plausible
/// frame header starts (syncword + defined codec id + parseable header).
/// Intended for resynchronisation after corruption; payload bytes can
/// still produce false positives, so callers should confirm that the
/// following frame also parses.
pub fn find_next_sync(data: &[u8], from: usize) -> Option<usize> {
    let mut pos = from;
    while pos + 2 <= data.len() {
        if data[pos] == 0xff && (data[pos + 1] & 0xf0) == 0xf0 {
            let mut reader = BitReader::at_bit(data, pos * 8);
            if parse_frame_header(&mut reader).is_ok() {
                return Some(pos);
            }
        }
        pos += 1;
    }
    None
}

//! MSB-first bit reader (the standard's `bslbf` / `uimsbf` order).
//!
//! Clean-room original code. The only input used to design this module is
//! the field syntax of T/AI 109.3 appendix A (AATF frame / frame header)
//! and the definition of `bslbf`/`uimsbf` in its clause 5: bits are read
//! most-significant-bit first within each byte, bytes in stream order.

use core::fmt;

/// Errors produced while demuxing an AATF elementary stream.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DemuxError {
    /// A read ran past the end of the supplied buffer.
    UnexpectedEof {
        /// Bit position at which the read started.
        bit_pos: usize,
        /// Number of bits the read wanted.
        wanted_bits: usize,
        /// Number of bits actually remaining.
        remaining_bits: usize,
    },
    /// The 12-bit syncword was not `0xFFF` (appendix A, table A.4/A.2 note:
    /// syncword is twelve `1` bits).
    InvalidSyncword {
        /// Byte offset of the would-be frame start.
        byte_pos: usize,
        /// The 12 bits that were found instead.
        found: u16,
    },
    /// `audio_codec_id` values 3..=15 are reserved; appendix A only defines
    /// a frame header for ids 0, 1 and 2, so such a frame cannot be parsed.
    UnsupportedCodecId(u8),
    /// A length derived from the header does not fit inside the buffer, or
    /// does not land on the next syncword / end of stream.
    BadFrameLength {
        /// Byte offset of the frame start.
        byte_pos: usize,
        /// The candidate frame length in bytes.
        frame_len: usize,
        /// Bytes remaining in the buffer from `byte_pos`.
        remaining: usize,
    },
}

impl fmt::Display for DemuxError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            DemuxError::UnexpectedEof {
                bit_pos,
                wanted_bits,
                remaining_bits,
            } => write!(
                f,
                "unexpected end of stream at bit {bit_pos}: wanted {wanted_bits} bits, {remaining_bits} remain"
            ),
            DemuxError::InvalidSyncword { byte_pos, found } => write!(
                f,
                "invalid syncword at byte {byte_pos}: found 0x{found:03x}, expected 0xfff"
            ),
            DemuxError::UnsupportedCodecId(id) => {
                write!(f, "unsupported/reserved audio_codec_id {id}")
            }
            DemuxError::BadFrameLength {
                byte_pos,
                frame_len,
                remaining,
            } => write!(
                f,
                "bad frame length {frame_len} at byte {byte_pos} ({remaining} bytes remain)"
            ),
        }
    }
}

impl std::error::Error for DemuxError {}

/// A cursor over a byte slice that reads fields of arbitrary bit width,
/// most significant bit first.
#[derive(Debug, Clone)]
pub struct BitReader<'a> {
    data: &'a [u8],
    bit_pos: usize,
}

impl<'a> BitReader<'a> {
    pub fn new(data: &'a [u8]) -> Self {
        BitReader { data, bit_pos: 0 }
    }

    /// Start reading at an absolute bit position.
    pub fn at_bit(data: &'a [u8], bit_pos: usize) -> Self {
        BitReader { data, bit_pos }
    }

    pub fn data(&self) -> &'a [u8] {
        self.data
    }

    /// Current absolute bit position.
    pub fn bit_pos(&self) -> usize {
        self.bit_pos
    }

    /// Current byte position (floor of `bit_pos / 8`).
    pub fn byte_pos(&self) -> usize {
        self.bit_pos / 8
    }

    pub fn is_byte_aligned(&self) -> bool {
        self.bit_pos % 8 == 0
    }

    pub fn bits_remaining(&self) -> usize {
        self.data.len() * 8 - self.bit_pos.min(self.data.len() * 8)
    }

    pub fn seek_bit(&mut self, bit_pos: usize) {
        self.bit_pos = bit_pos;
    }

    /// Read a single bit as `0`/`1`.
    pub fn read_bit(&mut self) -> Result<u32, DemuxError> {
        self.read_bits(1)
    }

    /// Read `n` bits (0..=32) as an unsigned integer, MSB first.
    /// Reading 0 bits always succeeds and returns 0.
    pub fn read_bits(&mut self, n: usize) -> Result<u32, DemuxError> {
        debug_assert!(n <= 32);
        if n == 0 {
            return Ok(0);
        }
        let remaining = self.bits_remaining();
        if remaining < n {
            return Err(DemuxError::UnexpectedEof {
                bit_pos: self.bit_pos,
                wanted_bits: n,
                remaining_bits: remaining,
            });
        }
        let mut value: u32 = 0;
        for _ in 0..n {
            let byte = self.data[self.bit_pos / 8];
            let shift = 7 - (self.bit_pos % 8);
            value = (value << 1) | u32::from((byte >> shift) & 1);
            self.bit_pos += 1;
        }
        Ok(value)
    }

    /// Read `n` bits without advancing the cursor.
    pub fn peek_bits(&self, n: usize) -> Result<u32, DemuxError> {
        let mut clone = self.clone();
        clone.read_bits(n)
    }

    /// Advance `n` bits without returning their value.
    pub fn skip_bits(&mut self, n: usize) -> Result<(), DemuxError> {
        let remaining = self.bits_remaining();
        if remaining < n {
            return Err(DemuxError::UnexpectedEof {
                bit_pos: self.bit_pos,
                wanted_bits: n,
                remaining_bits: remaining,
            });
        }
        self.bit_pos += n;
        Ok(())
    }

    /// `byte_alignment()` from the syntax: skip bits up to the next byte
    /// boundary. Returns `(padding_bit_count, padding_value)` so callers can
    /// check that the padding is zero, as encoders are expected to write it.
    pub fn align_to_byte(&mut self) -> Result<(usize, u32), DemuxError> {
        let pad = (8 - (self.bit_pos % 8)) % 8;
        let value = self.read_bits(pad)?;
        Ok((pad, value))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_msb_first_across_bytes() {
        // 11111111 11110010 00000000 ...
        let data = [0xff, 0xf2, 0x00, 0x7b];
        let mut r = BitReader::new(&data);
        assert_eq!(r.read_bits(12).unwrap(), 0xfff); // syncword
        assert_eq!(r.read_bits(4).unwrap(), 0x2); // audio_codec_id
        assert_eq!(r.read_bits(1).unwrap(), 0); // anc_data_index
        assert_eq!(r.bit_pos(), 17);
        assert_eq!(r.peek_bits(7).unwrap(), 0);
        assert_eq!(r.bit_pos(), 17, "peek must not advance");
    }

    #[test]
    fn zero_bit_read_and_alignment() {
        let data = [0b1010_1100, 0x42];
        let mut r = BitReader::new(&data);
        assert_eq!(r.read_bits(0).unwrap(), 0);
        assert_eq!(r.read_bits(3).unwrap(), 0b101);
        let (pad, value) = r.align_to_byte().unwrap();
        assert_eq!((pad, value), (5, 0b0_1100));
        assert!(r.is_byte_aligned());
        assert_eq!(r.read_bits(8).unwrap(), 0x42);
        // Aligning when already aligned is a no-op.
        assert_eq!(r.align_to_byte().unwrap(), (0, 0));
    }

    #[test]
    fn eof_is_an_error_not_a_panic() {
        let data = [0xff];
        let mut r = BitReader::new(&data);
        assert_eq!(r.read_bits(8).unwrap(), 0xff);
        match r.read_bits(1) {
            Err(DemuxError::UnexpectedEof {
                wanted_bits: 1,
                remaining_bits: 0,
                ..
            }) => {}
            other => panic!("expected UnexpectedEof, got {other:?}"),
        }
        assert!(r.skip_bits(9).is_err());
    }

    #[test]
    fn seek_and_remaining() {
        let data = [0x12, 0x34, 0x56];
        let mut r = BitReader::at_bit(&data, 4);
        assert_eq!(r.bits_remaining(), 20);
        assert_eq!(r.read_bits(8).unwrap(), 0x23);
        r.seek_bit(0);
        assert_eq!(r.read_bits(16).unwrap(), 0x1234);
    }
}

//! AATF frame header parsing, following the syntax tables of
//! T/AI 109.3 appendix A:
//!
//! * table A.4 `aatf_frame()` — syncword, `audio_codec_id`,
//!   `anc_data_index`, then (for codec ids < 3) the frame header, an
//!   optional `frame_error_check()` for codec id 2, and `byte_alignment()`;
//! * table A.6 `aatf_frame_header()` — the conditional fields below;
//! * tables A.8 / A.9 — `channel_number_index` and
//!   `sampling_frequency_index` meanings;
//! * tables A.15..A.20 — `bitrate_index` meanings for codec id 2.
//!
//! Clean-room original code: field order and widths come from the public
//! standard's syntax tables, everything else (types, API, error handling,
//! validation) is written from scratch for this project.
//!
//! Two interpretation notes, recorded honestly because the standard's
//! prose for them could not be machine-read from the local PDF copy
//! (its Chinese text layer is not extractable; the syntax tables are):
//!
//! 1. `channel_number {4;8}` for codec id 1 is implemented as a 4-bit
//!    value where `0xf` escapes to a following 8-bit value. This matches
//!    the `{4;8}` notation and the accompanying note that mentions the
//!    thresholds 16 / `0xf` / 8 bits.
//! 2. The two 8-bit `crc_check` fields are extracted but not verified:
//!    the CRC polynomial / coverage is defined by reference to
//!    GB/T 17191 (`rpchof`) and could not be confirmed from the local
//!    copy. On the real file both fields vary frame to frame while every
//!    other header field is constant, so they evidently cover more than
//!    the preceding header bits.

use crate::bitreader::{BitReader, DemuxError};

/// The 12-bit AATF syncword: twelve `1` bits.
pub const SYNCWORD: u16 = 0xfff;

/// Sampling rates for `sampling_frequency_index` 0x0..=0x8 (table A.9).
/// Indices 0x9..=0xe are reserved; 0xf means an explicit 24-bit
/// `sampling_frequency` follows, but only for codec id 1.
const SAMPLING_RATES: [u32; 9] = [
    192_000, 96_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 8_000,
];

/// `(layout name, channel count)` for `channel_number_index` (table A.8).
/// Indices 0xd..=0x7f are reserved.
const CHANNEL_LAYOUTS: [(&str, u16); 13] = [
    ("mono", 1),           // 0x0
    ("stereo", 2),         // 0x1
    ("5.1", 6),            // 0x2
    ("7.1", 8),            // 0x3
    ("10.2", 12),          // 0x4
    ("22.2", 24),          // 0x5
    ("4.0/FOA", 4),        // 0x6
    ("5.1.2", 8),          // 0x7
    ("5.1.4", 10),         // 0x8
    ("7.1.2", 10),         // 0x9
    ("7.1.4", 12),         // 0xa
    ("3rd-order HOA", 16), // 0xb
    ("2nd-order HOA", 9),  // 0xc
];

/// Total bitrate in kb/s for codec id 2, coding profile 0, keyed by
/// `channel_number_index`, from tables A.15..A.18 (immersive layouts).
/// Only the layouts whose table is explicitly labelled for codec id 2
/// are resolved here; other configurations return `None` rather than a
/// guessed number. `None` entries inside a row are reserved indices.
fn codec2_bitrate_kbps(channel_number_index: u8, bitrate_index: u8) -> Option<u32> {
    // Rows transcribed from the appendix A tables (total kb/s column).
    let row: &[Option<u32>] = match channel_number_index {
        // Table A.15: 5.1.2
        0x7 => &[Some(152), Some(320), Some(480), Some(576)],
        // Table A.16: 5.1.4
        0x8 => &[
            Some(176),
            Some(384),
            Some(576),
            Some(704),
            Some(256),
            Some(448),
        ],
        // Table A.17: 7.1.2
        0x9 => &[Some(216), Some(480), Some(576), Some(384), Some(768)],
        // Table A.18: 7.1.4
        0xa => &[Some(240), Some(608), Some(384), Some(512), Some(832)],
        // Table A.19: 2nd-order HOA
        0xc => &[
            Some(192),
            Some(256),
            Some(320),
            Some(384),
            Some(480),
            Some(512),
            Some(640),
        ],
        // Table A.20: 3rd-order HOA
        0xb => &[
            Some(256),
            Some(320),
            Some(384),
            Some(512),
            Some(640),
            Some(896),
        ],
        _ => return None,
    };
    row.get(bitrate_index as usize).copied().flatten()
}

/// A parsed AATF frame header. Conditional syntax fields are `Option`s;
/// `None` means the field is not present for this codec/profile combo.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FrameHeader {
    pub syncword: u16,
    /// 0 = general audio, 1 = lossless, 2 = neural-network codec (av3a).
    pub audio_codec_id: u8,
    pub anc_data_index: bool,
    /// Codec id 2 only: 0/1 defined, 2..=7 reserved.
    pub nn_type: Option<u8>,
    /// 0 = channel-based, 1 = sound-bed + objects, 2 = HOA; 3..=7 reserved.
    pub coding_profile: u8,
    pub sampling_frequency_index: u8,
    /// Explicit 24-bit rate, present only for codec id 1 with index 0xf.
    pub explicit_sampling_frequency: Option<u32>,
    /// Resolved sampling rate in Hz, if the index (or explicit value)
    /// defines one.
    pub sampling_frequency_hz: Option<u32>,
    /// Codec ids 0/1 only: 16-bit raw frame length field, as stored.
    /// (Its exact unit/coverage is one of the prose items that could not
    /// be machine-read; the iterator treats it as a candidate total
    /// frame length in bytes and verifies it against the next syncword.)
    pub raw_frame_length: Option<u16>,
    /// `aatf_error_check()` crc_check, 8 bits, extracted not verified.
    pub aatf_crc_check: u8,
    pub channel_number_index: Option<u8>,
    /// Resolved channel count where the syntax defines one directly.
    pub channel_number: Option<u16>,
    /// Layout name from table A.8, when `channel_number_index` is defined.
    pub channel_layout: Option<&'static str>,
    /// Profile 1 only: 0 = objects only, 1 = sound bed + objects.
    pub sound_bed_type: Option<u8>,
    /// Profile 1 only, as stored; the object channel count is this + 1.
    pub object_channel_number: Option<u8>,
    pub bitrate_index_per_channel: Option<u8>,
    /// Profile 2 only, as stored; equals `hoa_order + 1`.
    pub order: Option<u8>,
    /// 0 = 8 bit, 1 = 16 bit, 2 = 24 bit, 3 = reserved.
    pub resolution: u8,
    pub bitrate_index: Option<u8>,
    /// Resolved total bitrate in kb/s where an appendix A table that we
    /// could read defines it (codec id 2 immersive/HOA layouts).
    pub bitrate_kbps: Option<u32>,
    /// Codec id 0 only.
    pub bitstream_type: Option<bool>,
    /// Codec id 2 only: `frame_error_check()` crc_check that follows the
    /// header, before byte alignment. Extracted, not verified.
    pub frame_crc_check: Option<u8>,
    /// Bits consumed from the frame start through the header (including
    /// the codec-2 frame CRC), before byte alignment.
    pub header_bits: usize,
    /// Byte offset of the raw data block relative to the frame start,
    /// after `byte_alignment()`.
    pub payload_byte_offset: usize,
    /// Number of alignment padding bits skipped, and their value
    /// (expected to be zero).
    pub alignment_padding_bits: usize,
    pub alignment_padding_value: u32,
}

impl FrameHeader {
    /// Samples per frame assumed for length derivation. The immersive
    /// (multi-channel) path of the standard works on 1024-sample frames;
    /// this is corroborated by the real file: 832 kb/s at 44.1 kHz over
    /// 1024 samples is 2414.875 bytes, i.e. the observed 2415-byte frame.
    pub const SAMPLES_PER_FRAME: u32 = 1024;

    /// Estimated total frame length in bytes for codec id 2, which has no
    /// length field: `ceil(bitrate * samples / (sampling_rate * 8))`.
    /// Returns `None` when bitrate or sampling rate is unresolved.
    pub fn estimated_frame_len(&self) -> Option<usize> {
        let kbps = u64::from(self.bitrate_kbps?);
        let hz = u64::from(self.sampling_frequency_hz?);
        if hz == 0 {
            return None;
        }
        let bits = kbps * 1000 * u64::from(Self::SAMPLES_PER_FRAME);
        let bytes = bits.div_ceil(hz * 8);
        usize::try_from(bytes).ok()
    }

    /// Semantic problems that do not prevent parsing: reserved field
    /// values and non-zero alignment padding. An empty list means the
    /// header is fully within the defined syntax.
    pub fn anomalies(&self) -> Vec<String> {
        let mut out = Vec::new();
        if let Some(nn) = self.nn_type {
            if nn > 1 {
                out.push(format!("nn_type {nn} is reserved"));
            }
        }
        if self.coding_profile > 2 {
            out.push(format!(
                "coding_profile {} is reserved",
                self.coding_profile
            ));
        }
        if self.sampling_frequency_hz.is_none() {
            out.push(format!(
                "sampling_frequency_index {:#x} does not define a rate",
                self.sampling_frequency_index
            ));
        }
        if let Some(idx) = self.channel_number_index {
            if idx as usize >= CHANNEL_LAYOUTS.len() {
                out.push(format!("channel_number_index {idx:#x} is reserved"));
            }
        }
        if self.resolution > 2 {
            out.push(format!("resolution {} is reserved", self.resolution));
        }
        if let Some(sbt) = self.sound_bed_type {
            if sbt > 1 {
                out.push(format!("sound_bed_type {sbt} is reserved"));
            }
        }
        if self.alignment_padding_value != 0 {
            out.push(format!(
                "byte_alignment padding is {:#x}, expected 0",
                self.alignment_padding_value
            ));
        }
        out
    }
}

/// Parse one AATF frame header starting at the reader's current position,
/// which must be byte-aligned at a frame boundary. On success the reader
/// is positioned at the first payload byte (after byte alignment).
pub fn parse_frame_header(reader: &mut BitReader<'_>) -> Result<FrameHeader, DemuxError> {
    let start_bit = reader.bit_pos();
    let start_byte = reader.byte_pos();

    // aatf_frame() prefix (table A.4).
    let syncword = reader.read_bits(12)? as u16;
    if syncword != SYNCWORD {
        return Err(DemuxError::InvalidSyncword {
            byte_pos: start_byte,
            found: syncword,
        });
    }
    let audio_codec_id = reader.read_bits(4)? as u8;
    let anc_data_index = reader.read_bits(1)? != 0;
    if audio_codec_id >= 3 {
        // Appendix A defines no header for reserved codec ids.
        return Err(DemuxError::UnsupportedCodecId(audio_codec_id));
    }

    // aatf_frame_header() (table A.6).
    let nn_type = if audio_codec_id == 2 {
        Some(reader.read_bits(3)? as u8)
    } else {
        None
    };
    let coding_profile = reader.read_bits(3)? as u8;
    let sampling_frequency_index = reader.read_bits(4)? as u8;
    let explicit_sampling_frequency = if audio_codec_id == 1 && sampling_frequency_index == 0xf {
        Some(reader.read_bits(24)?)
    } else {
        None
    };
    let sampling_frequency_hz = match explicit_sampling_frequency {
        Some(hz) if hz != 0 && hz != 0xff_ffff => Some(hz),
        Some(_) => None,
        None => SAMPLING_RATES
            .get(sampling_frequency_index as usize)
            .copied(),
    };

    let raw_frame_length = if audio_codec_id != 2 {
        Some(reader.read_bits(16)? as u16)
    } else {
        None
    };

    let aatf_crc_check = reader.read_bits(8)? as u8;

    let mut channel_number_index = None;
    let mut channel_number = None;
    let mut channel_layout = None;
    let mut sound_bed_type = None;
    let mut object_channel_number = None;
    let mut bitrate_index_per_channel = None;
    let mut bitrate_index = None;
    let mut order = None;

    let mut read_channel_index = |reader: &mut BitReader<'_>| -> Result<(), DemuxError> {
        let idx = reader.read_bits(7)? as u8;
        channel_number_index = Some(idx);
        if let Some((name, count)) = CHANNEL_LAYOUTS.get(idx as usize) {
            channel_layout = Some(*name);
            channel_number = Some(*count);
        }
        Ok(())
    };

    match audio_codec_id {
        0 => read_channel_index(reader)?,
        1 => {
            // channel_number {4;8}: 0xf escapes to an 8-bit value
            // (interpretation note 1 in the module docs).
            let first = reader.read_bits(4)? as u16;
            channel_number = Some(if first == 0xf {
                reader.read_bits(8)? as u16
            } else {
                first
            });
        }
        _ => match coding_profile {
            0 => read_channel_index(reader)?,
            1 => {
                let sbt = reader.read_bits(2)? as u8;
                sound_bed_type = Some(sbt);
                if sbt == 0 {
                    object_channel_number = Some(reader.read_bits(7)? as u8);
                    bitrate_index_per_channel = Some(reader.read_bits(4)? as u8);
                } else if sbt == 1 {
                    read_channel_index(reader)?;
                    bitrate_index = Some(reader.read_bits(4)? as u8);
                    object_channel_number = Some(reader.read_bits(7)? as u8);
                    bitrate_index_per_channel = Some(reader.read_bits(4)? as u8);
                }
            }
            2 => {
                order = Some(reader.read_bits(4)? as u8);
            }
            _ => {}
        },
    }

    let resolution = reader.read_bits(2)? as u8;

    if audio_codec_id == 0 || (audio_codec_id == 2 && coding_profile != 1) {
        bitrate_index = Some(reader.read_bits(4)? as u8);
    }

    let bitstream_type = if audio_codec_id == 0 {
        Some(reader.read_bits(1)? != 0)
    } else {
        None
    };

    // Back in aatf_frame(): codec id 2 carries a frame_error_check()
    // right after the header, then byte_alignment() for every codec.
    let frame_crc_check = if audio_codec_id == 2 {
        Some(reader.read_bits(8)? as u8)
    } else {
        None
    };

    let header_bits = reader.bit_pos() - start_bit;
    let (alignment_padding_bits, alignment_padding_value) = reader.align_to_byte()?;
    let payload_byte_offset = reader.byte_pos() - start_byte;

    let bitrate_kbps = match (
        audio_codec_id,
        coding_profile,
        channel_number_index,
        bitrate_index,
    ) {
        (2, 0, Some(chan_idx), Some(br_idx)) => codec2_bitrate_kbps(chan_idx, br_idx),
        (2, 2, _, Some(br_idx)) => match order {
            // HOA: order field is hoa_order + 1; tables A.19/A.20 are
            // keyed by the HOA order itself.
            Some(3) => codec2_bitrate_kbps(0xc, br_idx),
            Some(4) => codec2_bitrate_kbps(0xb, br_idx),
            _ => None,
        },
        _ => None,
    };

    Ok(FrameHeader {
        syncword,
        audio_codec_id,
        anc_data_index,
        nn_type,
        coding_profile,
        sampling_frequency_index,
        explicit_sampling_frequency,
        sampling_frequency_hz,
        raw_frame_length,
        aatf_crc_check,
        channel_number_index,
        channel_number,
        channel_layout,
        sound_bed_type,
        object_channel_number,
        bitrate_index_per_channel,
        order,
        resolution,
        bitrate_index,
        bitrate_kbps,
        bitstream_type,
        frame_crc_check,
        header_bits,
        payload_byte_offset,
        alignment_padding_bits,
        alignment_padding_value,
    })
}

/// Convenience wrapper: parse the header of a single frame held in `data`
/// (for example one MP4 sample). The payload is `data[header.payload_byte_offset..]`.
pub fn parse_frame_header_bytes(data: &[u8]) -> Result<FrameHeader, DemuxError> {
    let mut reader = BitReader::new(data);
    parse_frame_header(&mut reader)
}

//! Clean-room demuxer for AVS3 Audio Vivid (av3a) AATF elementary
//! streams, written from the public T/AI 109.3 appendix A syntax only.
//! No upstream decoder code was consulted or copied.
//!
//! Scope of this first version: MSB-first [`BitReader`], AATF frame
//! header parsing ([`parse_frame_header`]) and verified frame iteration
//! ([`FrameIter`]). Entropy decoding / neural inverse transform are
//! separate modules and are not part of this crate.

pub mod bitreader;
pub mod frame;
pub mod header;

pub use bitreader::{BitReader, DemuxError};
pub use frame::{find_next_sync, Frame, FrameIter};
pub use header::{parse_frame_header, parse_frame_header_bytes, FrameHeader, SYNCWORD};

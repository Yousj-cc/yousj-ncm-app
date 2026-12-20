//! Clean-room NN inverse transform for T/AI 109.3 (AV3A), `nn_type == 0`.
//!
//! Original implementation written from the public standard's structure
//! only (see `SPEC.md` in this crate root and
//! `../docs/batch2/14-nn.md`). No upstream decoder code was consulted
//! or copied; no real weights are bundled — the transcribed
//! appendix B tables (3315 values) are injected by the caller.
//!
//! Two networks (standard §7.3.3.4 / §7.3.3.10, tables 15/16):
//!
//! - **Context decoder** ([`ContextDecoder`]): 3 transposed-CNN layers,
//!   kernel 3/3/3, stride 2/2/1, 16→16→16→16 channels,
//!   ReLU/ReLU/none, bias on every layer. Input `16ch × 16`,
//!   output `16ch × 64` (base codebook-selection information).
//!   Weights: appendix B tables B.2–B.7 (2352 values).
//! - **Base decoder** ([`BaseDecoder`]): 4 transposed-CNN layers,
//!   kernel 5/5/5/5, stride 2/2/2/2, 16→8→4→2→1 channels,
//!   IGDN/IGDN/IGDN/none, bias on every layer. Input `16ch × 64`,
//!   output `1ch × 1024` (reconstructed MDCT coefficients).
//!   Weights: appendix B tables B.10–B.23 (963 values).
//!
//! Note: appendix D.6 (`data/nn_params/`, 3298 values) is the
//! *encoder* mirror (BaseEncoder/ContextEncoder, GDN). Its parameters
//! must **not** be fed to these decoders; only its structure confirms
//! the topology. Decoder weights come from appendix B.
//!
//! # Settled defaults (batch 4, from batch-3 silent-frame evidence)
//!
//! [`TopologyOptions::default`] — used by `from_weights` and
//! `from_appendix_b_tables` on both decoders — is: kernel layout
//! [`WeightLayout::KOutIn`] (`[k][out][in]` print order; the old
//! `OutKIn` default is overturned), per-network kernel flip
//! (context `false`, base `true`), same crop, zero padding, and
//! IGDN in the multiply direction `y = x·sqrt(beta + Σγx²)`.
//! Silent-input floor under these defaults: base output
//! mean ≈ −0.003 / RMS ≈ 0.131, context output mean ≈ 0.117
//! (anchor 0.11). See [`TopologyOptions`] and `SPEC.md` §4 for
//! the evidence and the remaining open items (absolute mirror
//! orientation, gamma transpose).
//!
//! # Precision contract (ARCHITECTURE.md §6)
//!
//! All arithmetic is sequential `f32`: no `f64` intermediates, no
//! `mul_add` (FMA contraction), no parallel/tree reduction. The exact
//! accumulation order is documented on [`TransposedConv1d::forward`]
//! and [`Igdn::apply_in_place`] and pinned by tests, so results are
//! bit-reproducible across targets. Whether this order matches the
//! standard's (not yet extracted) pseudocode loop order is an open
//! alignment item — see `SPEC.md` §4.

pub mod conv;
pub mod igdn;
pub mod network;

pub use conv::{same_crops, TransposedConv1d, WeightLayout};
pub use igdn::Igdn;
pub use network::{
    BaseDecoder, BaseLayerWeights, ContextDecoder, ConvWeights, IgdnWeights, Layer,
    LayerActivation, Network, TableSpec, TopologyOptions, BASE_TABLES, CONTEXT_TABLES,
    DECODE_TABLES,
};

use std::fmt;

/// Errors returned by this crate. Constructors validate injected
/// weights; forward passes validate shapes. Nothing panics on
/// malformed input, and missing weights are reported, never guessed.
#[derive(Debug, Clone, PartialEq)]
pub enum Error {
    /// A required weight table/slice was absent or empty.
    MissingWeights { field: &'static str },
    /// A weight/input slice has the wrong length.
    LengthMismatch {
        field: &'static str,
        expected: usize,
        actual: usize,
    },
    /// Feature-map shape does not match what a layer/network expects.
    ShapeMismatch {
        field: &'static str,
        expected_channels: usize,
        expected_len: usize,
        actual_channels: usize,
        actual_len: usize,
    },
    /// Structurally invalid configuration (zero stride/kernel, crops
    /// that would erase the output, broken layer chaining, ...).
    InvalidConfig { field: &'static str },
    /// An injected weight is NaN or infinite.
    NonFiniteWeight { field: &'static str, index: usize },
    /// IGDN norm argument `beta_i + Σ_j gamma_ij·x_j²` went negative,
    /// so its square root is undefined. Surfaced, not clamped.
    NegativeIgdnNorm {
        channel: usize,
        position: usize,
        value: f32,
    },
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::MissingWeights { field } => write!(f, "missing weights: {field}"),
            Error::LengthMismatch {
                field,
                expected,
                actual,
            } => write!(
                f,
                "{field} length mismatch: expected {expected}, got {actual}"
            ),
            Error::ShapeMismatch {
                field,
                expected_channels,
                expected_len,
                actual_channels,
                actual_len,
            } => write!(
                f,
                "{field} shape mismatch: expected {expected_channels}ch x {expected_len}, \
                 got {actual_channels}ch x {actual_len}"
            ),
            Error::InvalidConfig { field } => write!(f, "invalid config: {field}"),
            Error::NonFiniteWeight { field, index } => {
                write!(f, "non-finite weight in {field} at index {index}")
            }
            Error::NegativeIgdnNorm {
                channel,
                position,
                value,
            } => write!(
                f,
                "IGDN norm argument negative at channel {channel}, position {position}: {value}"
            ),
        }
    }
}

impl std::error::Error for Error {}

pub type Result<T> = std::result::Result<T, Error>;

/// Channel-major feature map: `data[ch * len + i]`.
#[derive(Debug, Clone, PartialEq)]
pub struct FeatureMap {
    pub channels: usize,
    pub len: usize,
    pub data: Vec<f32>,
}

impl FeatureMap {
    pub fn new(channels: usize, len: usize, data: Vec<f32>) -> Result<Self> {
        if channels == 0 || len == 0 {
            return Err(Error::InvalidConfig {
                field: "feature map dimensions must be non-zero",
            });
        }
        let expected = channels.checked_mul(len).ok_or(Error::InvalidConfig {
            field: "feature map size overflow",
        })?;
        if data.len() != expected {
            return Err(Error::LengthMismatch {
                field: "feature map data",
                expected,
                actual: data.len(),
            });
        }
        Ok(Self {
            channels,
            len,
            data,
        })
    }

    pub fn zeros(channels: usize, len: usize) -> Result<Self> {
        if channels == 0 || len == 0 {
            return Err(Error::InvalidConfig {
                field: "feature map dimensions must be non-zero",
            });
        }
        let n = channels.checked_mul(len).ok_or(Error::InvalidConfig {
            field: "feature map size overflow",
        })?;
        Ok(Self {
            channels,
            len,
            data: vec![0.0; n],
        })
    }

    #[inline]
    pub fn at(&self, ch: usize, i: usize) -> f32 {
        self.data[ch * self.len + i]
    }
}

/// Decode little-endian `f32` weight bytes (the `.f32` file format
/// used by the transcription pipeline) without any decimal round-trip,
/// preserving bit patterns exactly.
pub fn f32_from_le_bytes(field: &'static str, bytes: &[u8]) -> Result<Vec<f32>> {
    if bytes.is_empty() {
        return Err(Error::MissingWeights { field });
    }
    if bytes.len() % 4 != 0 {
        return Err(Error::LengthMismatch {
            field,
            expected: bytes.len() / 4 * 4,
            actual: bytes.len(),
        });
    }
    Ok(bytes
        .chunks_exact(4)
        .map(|c| f32::from_le_bytes([c[0], c[1], c[2], c[3]]))
        .collect())
}

pub(crate) fn check_weights(field: &'static str, w: &[f32], expected: usize) -> Result<()> {
    if w.is_empty() && expected > 0 {
        return Err(Error::MissingWeights { field });
    }
    if w.len() != expected {
        return Err(Error::LengthMismatch {
            field,
            expected,
            actual: w.len(),
        });
    }
    for (index, v) in w.iter().enumerate() {
        if !v.is_finite() {
            return Err(Error::NonFiniteWeight { field, index });
        }
    }
    Ok(())
}

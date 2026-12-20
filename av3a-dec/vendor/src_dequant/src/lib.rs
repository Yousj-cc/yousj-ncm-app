//! Clean-room inverse quantization + spectrum ungrouping for T/AI 109.3.
//!
//! Original implementation written from the public standard text only
//! (see `SPEC.md` in this crate root for the clause-by-clause summary).
//! No upstream decoder code was consulted or copied.
//!
//! Two modules:
//! - [`dequant`]: linear scalar inverse quantization, noise filling of
//!   zero-quantized coefficients, and feature-scale adjustment
//!   (standard §7.3.3).
//! - [`ungroup`]: short-window spectrum inverse grouping — within-group
//!   deinterleaving plus restoring the 8 sub-blocks to temporal order
//!   (standard §7.4).
//!
//! Parameters the standard leaves unspecified in the relevant clauses
//! (scalar quantizer step/offset, noise generator, noise-fill ranges,
//! permutation) are injectable; defaults are clearly-marked placeholders.

pub mod dequant;
pub mod ungroup;

use std::fmt;

/// Errors returned by this crate. All fallible entry points validate their
/// inputs instead of panicking on malformed side information.
#[derive(Debug, Clone, PartialEq)]
pub enum Error {
    /// A quantized side-information index was outside its bit-field range.
    IndexOutOfRange {
        field: &'static str,
        value: u32,
        max: u32,
    },
    /// Input and output slice lengths disagree (or a required length is wrong).
    LengthMismatch { expected: usize, actual: usize },
    /// A parameter that must be finite and non-zero was not.
    InvalidParameter { field: &'static str },
    /// `featureScale` evaluated to zero, so dividing by it is undefined.
    /// The standard does not specify this case (`scaleQIdx == 0` with
    /// `isFeatAmplified == 0`); surfaced as an error rather than clamped.
    ZeroFeatureScale,
    /// Grouping side information is inconsistent (e.g. two groups claimed
    /// but every sub-block belongs to the same group, which the encoder
    /// never produces — see standard appendix D.4.2).
    InvalidGrouping,
    /// A caller-supplied permutation is not a bijection on `0..len`.
    InvalidPermutation,
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::IndexOutOfRange { field, value, max } => {
                write!(f, "{field} index {value} out of range 0..={max}")
            }
            Error::LengthMismatch { expected, actual } => {
                write!(f, "length mismatch: expected {expected}, got {actual}")
            }
            Error::InvalidParameter { field } => write!(f, "invalid parameter: {field}"),
            Error::ZeroFeatureScale => write!(f, "featureScale is zero"),
            Error::InvalidGrouping => write!(f, "invalid grouping side information"),
            Error::InvalidPermutation => write!(f, "permutation is not a bijection"),
        }
    }
}

impl std::error::Error for Error {}

pub type Result<T> = std::result::Result<T, Error>;

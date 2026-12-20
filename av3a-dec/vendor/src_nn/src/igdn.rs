//! Inverse generalized divisive normalization (IGDN), the activation
//! of the first three base-decoder layers (§7.3.3.10).
//!
//! Formula (standard IGDN, the inverse of the encoder-side GDN):
//!
//! ```text
//! y_i = x_i · sqrt(beta_i + Σ_j gamma_ij · x_j²)
//! ```
//!
//! applied independently at each position across channels.
//! `beta` has one value per channel; `gamma` is a
//! `channels × channels` matrix in row-major `[i][j]` order
//! (output channel `i`, input channel `j`) unless
//! `gamma_transposed` is set.
//!
//! **The multiply direction is settled** (batch 3, tasks 06/07):
//! the divide direction (`x / sqrt(…)`, encoder-GDN style) and
//! no-IGDN both collapse the real-frame signal component
//! (RMS 7.175 → 0.0004 / 0.0566) and pin the silent output at the
//! last-layer bias ≈ 0.413, so neither is offered as a switch.
//! `gamma_transposed` stays `false`: on the transcribed weights
//! every gamma value is ≤ 2.63e-6 against beta ≥ 2.92, so the
//! transpose changes no output bit — undecidable and irrelevant
//! until the §7.3.3.10 formula page is checked (see `SPEC.md` §4).
//!
//! Precision contract: for each position ascending, each output
//! channel `i` ascending: `acc = beta_i`; for `j` ascending:
//! `acc += gamma_ij * (x_j * x_j)` as separate `f32` operations
//! (never `mul_add`, never `f64`); then `y_i = x_i * acc.sqrt()`.
//! All norms at a position are computed from the original `x`
//! before any `y` is written. A negative `acc` is an error, not a
//! clamp — with correctly transcribed weights it should not occur,
//! and silently clamping would hide a weight-mapping mistake.

use crate::{check_weights, Error, FeatureMap, Result};

#[derive(Debug, Clone)]
pub struct Igdn {
    pub channels: usize,
    pub gamma_transposed: bool,
    beta: Vec<f32>,
    gamma: Vec<f32>,
}

impl Igdn {
    pub fn new(
        channels: usize,
        beta: &[f32],
        gamma: &[f32],
        gamma_transposed: bool,
    ) -> Result<Self> {
        if channels == 0 {
            return Err(Error::InvalidConfig {
                field: "IGDN channels must be non-zero",
            });
        }
        check_weights("igdn beta", beta, channels)?;
        let gamma_len = channels.checked_mul(channels).ok_or(Error::InvalidConfig {
            field: "IGDN gamma size overflow",
        })?;
        check_weights("igdn gamma", gamma, gamma_len)?;
        Ok(Self {
            channels,
            gamma_transposed,
            beta: beta.to_vec(),
            gamma: gamma.to_vec(),
        })
    }

    #[inline]
    fn gamma(&self, i: usize, j: usize) -> f32 {
        if self.gamma_transposed {
            self.gamma[j * self.channels + i]
        } else {
            self.gamma[i * self.channels + j]
        }
    }

    pub fn apply_in_place(&self, x: &mut FeatureMap) -> Result<()> {
        if x.channels != self.channels {
            return Err(Error::ShapeMismatch {
                field: "igdn input",
                expected_channels: self.channels,
                expected_len: x.len,
                actual_channels: x.channels,
                actual_len: x.len,
            });
        }
        let mut norms = vec![0.0f32; self.channels];
        for p in 0..x.len {
            for i in 0..self.channels {
                let mut acc: f32 = self.beta[i];
                for j in 0..self.channels {
                    let xj = x.at(j, p);
                    acc += self.gamma(i, j) * (xj * xj);
                }
                if acc < 0.0 {
                    return Err(Error::NegativeIgdnNorm {
                        channel: i,
                        position: p,
                        value: acc,
                    });
                }
                norms[i] = acc.sqrt();
            }
            for i in 0..self.channels {
                let idx = i * x.len + p;
                x.data[idx] *= norms[i];
            }
        }
        Ok(())
    }
}

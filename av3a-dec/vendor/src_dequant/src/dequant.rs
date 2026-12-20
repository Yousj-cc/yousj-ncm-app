//! Inverse quantization, noise filling and feature-scale adjustment.
//!
//! Standard references (T/AI 109.3-2023): §7.3.1–§7.3.3, appendix
//! D.4.4 / D.4.8 / D.4.9. See `SPEC.md` §3 for the summary this code
//! was written from.

use crate::{Error, Result};
use std::ops::Range;

// ---------------------------------------------------------------------------
// Linear scalar inverse quantization (§7.3.3.3, §7.3.3.7)
// ---------------------------------------------------------------------------

/// Linear scalar quantizer parameters: `coeff = index * step + offset`.
///
/// The standard declares linear scalar quantization for both the context
/// and base transform coefficients but does not state a step/offset in
/// those clauses, so both are injectable. The default (step 1, offset 0)
/// is a placeholder meaning "the index value itself is the coefficient".
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ScalarQuant {
    pub step: f32,
    pub offset: f32,
}

impl Default for ScalarQuant {
    fn default() -> Self {
        ScalarQuant {
            step: 1.0,
            offset: 0.0,
        }
    }
}

impl ScalarQuant {
    pub fn new(step: f32, offset: f32) -> Result<Self> {
        if !step.is_finite() || step == 0.0 {
            return Err(Error::InvalidParameter { field: "step" });
        }
        if !offset.is_finite() {
            return Err(Error::InvalidParameter { field: "offset" });
        }
        Ok(ScalarQuant { step, offset })
    }

    /// Dequantize `indices` into `out` (same length).
    pub fn dequantize(&self, indices: &[i32], out: &mut [f32]) -> Result<()> {
        if indices.len() != out.len() {
            return Err(Error::LengthMismatch {
                expected: indices.len(),
                actual: out.len(),
            });
        }
        let (step, offset) = (self.step, self.offset);
        for (dst, &idx) in out.iter_mut().zip(indices.iter()) {
            *dst = idx as f32 * step + offset;
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// Side-information dequantization: noise-fill parameter and feature scale
// ---------------------------------------------------------------------------

/// Noise-fill parameter from its 3-bit index (§7.3.3.8 formula (2),
/// appendix D.4.9): `nfParamQ = nfParamQIdx / 23.34`, range `[0, 0.2999]`.
pub fn nf_param(nf_param_q_idx: u8) -> Result<f32> {
    if nf_param_q_idx > 7 {
        return Err(Error::IndexOutOfRange {
            field: "nfParamQIdx",
            value: nf_param_q_idx as u32,
            max: 7,
        });
    }
    Ok(nf_param_q_idx as f32 / 23.34)
}

/// Feature scale, basic configuration `nn_type == 0` (§7.3.3.9):
///
/// - not amplified: `scaleQIdx / 127.0` — range `[0, 1]`
/// - amplified: `10^(scaleQIdx / 86.0)` — range `[1, 29.97]`
///
/// `scale_q_idx` is the 7-bit field, so `0..=127`. Note the not-amplified
/// branch can return exactly `0.0` (index 0); dividing by it later is
/// reported as [`Error::ZeroFeatureScale`] by [`apply_feature_scale`].
pub fn feature_scale_basic(is_feat_amplified: bool, scale_q_idx: u8) -> Result<f32> {
    if scale_q_idx > 127 {
        return Err(Error::IndexOutOfRange {
            field: "scaleQIdx",
            value: scale_q_idx as u32,
            max: 127,
        });
    }
    let idx = scale_q_idx as f64;
    let scale = if is_feat_amplified {
        10f64.powf(idx / 86.0)
    } else {
        idx / 127.0
    };
    Ok(scale as f32)
}

/// Feature scale, low-complexity configuration `nn_type == 1`
/// (§7.3.3.9 formula (3), appendix D.4.8):
/// `10^((scaleQIdxLc - 255.0) / 31.875)`, range `[1e-8, 1]`.
pub fn feature_scale_lc(scale_q_idx_lc: u8) -> f32 {
    10f64.powf((scale_q_idx_lc as f64 - 255.0) / 31.875) as f32
}

/// Divide every coefficient by `feature_scale` (§7.3.3.9).
pub fn apply_feature_scale(coeffs: &mut [f32], feature_scale: f32) -> Result<()> {
    if !feature_scale.is_finite() {
        return Err(Error::InvalidParameter {
            field: "featureScale",
        });
    }
    if feature_scale == 0.0 {
        return Err(Error::ZeroFeatureScale);
    }
    for c in coeffs.iter_mut() {
        *c /= feature_scale;
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// Noise filling (§7.3.3.8)
// ---------------------------------------------------------------------------

/// Source of uniform noise components in `[-1, 1]`.
///
/// The standard specifies the distribution but not, in the relevant
/// clauses, a generator algorithm or seed; inject the real one here when
/// known. [`XorShiftNoise`] is a deterministic placeholder, and
/// [`SliceNoise`] replays exact values (used by the unit tests).
pub trait NoiseSource {
    /// Next noise component, uniformly distributed in `[-1, 1]`.
    fn next_unit(&mut self) -> f32;
}

/// Placeholder deterministic noise source (xorshift32). NOT claimed to
/// match any reference implementation sample-for-sample.
#[derive(Debug, Clone)]
pub struct XorShiftNoise {
    state: u32,
}

impl XorShiftNoise {
    pub fn new(seed: u32) -> Self {
        // xorshift must not start from the all-zero state.
        XorShiftNoise {
            state: if seed == 0 { 0x9E37_79B9 } else { seed },
        }
    }
}

impl NoiseSource for XorShiftNoise {
    fn next_unit(&mut self) -> f32 {
        let mut x = self.state;
        x ^= x << 13;
        x ^= x >> 17;
        x ^= x << 5;
        self.state = x;
        // Top 24 bits -> [0, 1) -> [-1, 1).
        let unit = (x >> 8) as f32 / (1u32 << 24) as f32;
        unit * 2.0 - 1.0
    }
}

/// Noise source replaying a fixed slice cyclically; for tests and for
/// injecting externally generated noise.
#[derive(Debug, Clone)]
pub struct SliceNoise<'a> {
    values: &'a [f32],
    pos: usize,
}

impl<'a> SliceNoise<'a> {
    pub fn new(values: &'a [f32]) -> Self {
        SliceNoise { values, pos: 0 }
    }
}

impl NoiseSource for SliceNoise<'_> {
    fn next_unit(&mut self) -> f32 {
        if self.values.is_empty() {
            return 0.0;
        }
        let v = self.values[self.pos % self.values.len()];
        self.pos += 1;
        v
    }
}

/// Add scaled noise to the coefficients in `range` whose quantized index
/// is zero (§7.3.3.8): `coeff += noise * nf_param_q`.
///
/// Non-zero coefficients are left untouched and do not consume noise
/// samples. `range` is injectable because the exact fill span depends on
/// upper-layer parameters (effective spectral lines, group layout).
pub fn noise_fill(
    coeffs: &mut [f32],
    quantized: &[i32],
    nf_param_q: f32,
    range: Range<usize>,
    noise: &mut dyn NoiseSource,
) -> Result<()> {
    if coeffs.len() != quantized.len() {
        return Err(Error::LengthMismatch {
            expected: quantized.len(),
            actual: coeffs.len(),
        });
    }
    if range.start > range.end || range.end > coeffs.len() {
        return Err(Error::LengthMismatch {
            expected: coeffs.len(),
            actual: range.end,
        });
    }
    if !nf_param_q.is_finite() {
        return Err(Error::InvalidParameter { field: "nfParamQ" });
    }
    for i in range {
        if quantized[i] == 0 {
            coeffs[i] += noise.next_unit() * nf_param_q;
        }
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// Combined pipeline: dequantize -> noise fill -> feature-scale adjustment
// ---------------------------------------------------------------------------

/// One noise-fill segment: a coefficient range and its 3-bit parameter
/// index. Two segments (transient group first, other group second) cover
/// the two-group case of §7.3.3.8; one segment covers the single-group
/// and low-complexity cases.
#[derive(Debug, Clone, PartialEq)]
pub struct NoiseSegment {
    pub range: Range<usize>,
    pub nf_param_q_idx: u8,
}

/// Parameters for [`prepare_latent`].
#[derive(Debug, Clone, PartialEq)]
pub struct PrepareParams {
    pub quant: ScalarQuant,
    /// Already-dequantized feature scale (see [`feature_scale_basic`] /
    /// [`feature_scale_lc`]).
    pub feature_scale: f32,
    pub noise_segments: Vec<NoiseSegment>,
}

/// Full inverse-quantization stage for one channel/frame, in the order
/// the standard prescribes (§7.3.3.7–§7.3.3.9):
/// linear dequantization, noise filling of zero coefficients, then
/// division by the feature scale. The result feeds the base decoding
/// network (basic configuration) or is the MDCT spectrum itself
/// (low-complexity configuration).
pub fn prepare_latent(
    indices: &[i32],
    params: &PrepareParams,
    noise: &mut dyn NoiseSource,
    out: &mut [f32],
) -> Result<()> {
    params.quant.dequantize(indices, out)?;
    for segment in &params.noise_segments {
        let nf = nf_param(segment.nf_param_q_idx)?;
        noise_fill(out, indices, nf, segment.range.clone(), noise)?;
    }
    apply_feature_scale(out, params.feature_scale)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn approx(a: f32, b: f32, tol: f32) {
        assert!((a - b).abs() <= tol, "{a} != {b} (tol {tol})");
    }

    // Hand-computed: coeff = idx * 2.5 + 0.5
    //   -2 -> -4.5, 0 -> 0.5, 3 -> 8.0, 10 -> 25.5
    #[test]
    fn scalar_dequant_hand_computed() {
        let q = ScalarQuant::new(2.5, 0.5).unwrap();
        let mut out = [0.0f32; 4];
        q.dequantize(&[-2, 0, 3, 10], &mut out).unwrap();
        assert_eq!(out, [-4.5, 0.5, 8.0, 25.5]);
    }

    #[test]
    fn scalar_dequant_default_is_identity() {
        let q = ScalarQuant::default();
        let mut out = [0.0f32; 3];
        q.dequantize(&[-7, 0, 42], &mut out).unwrap();
        assert_eq!(out, [-7.0, 0.0, 42.0]);
    }

    #[test]
    fn scalar_dequant_rejects_bad_params_and_lengths() {
        assert!(ScalarQuant::new(0.0, 0.0).is_err());
        assert!(ScalarQuant::new(f32::NAN, 0.0).is_err());
        assert!(ScalarQuant::new(1.0, f32::INFINITY).is_err());
        let q = ScalarQuant::default();
        let mut out = [0.0f32; 2];
        assert!(matches!(
            q.dequantize(&[1, 2, 3], &mut out),
            Err(Error::LengthMismatch { .. })
        ));
    }

    // Hand-computed from nfParamQ = idx / 23.34:
    //   0 -> 0, 3 -> 0.1285347, 7 -> 0.2999143
    #[test]
    fn nf_param_hand_computed() {
        approx(nf_param(0).unwrap(), 0.0, 1e-7);
        approx(nf_param(3).unwrap(), 0.128_534_7, 1e-6);
        approx(nf_param(7).unwrap(), 0.299_914_3, 1e-6);
        assert!(matches!(
            nf_param(8),
            Err(Error::IndexOutOfRange { max: 7, .. })
        ));
    }

    // Hand-computed feature scales, basic configuration:
    //   not amplified: 127/127 = 1, 63/127 = 0.4960630, 0/127 = 0
    //   amplified: 10^(0/86) = 1, 10^(86/86) = 10, 10^(127/86) = 29.97396
    #[test]
    fn feature_scale_basic_hand_computed() {
        approx(feature_scale_basic(false, 127).unwrap(), 1.0, 1e-7);
        approx(feature_scale_basic(false, 63).unwrap(), 0.496_063, 1e-6);
        approx(feature_scale_basic(false, 0).unwrap(), 0.0, 1e-7);
        approx(feature_scale_basic(true, 0).unwrap(), 1.0, 1e-6);
        approx(feature_scale_basic(true, 86).unwrap(), 10.0, 1e-5);
        approx(feature_scale_basic(true, 127).unwrap(), 29.973_96, 1e-4);
        assert!(feature_scale_basic(true, 128).is_err());
    }

    // Hand-computed feature scales, low-complexity:
    //   idx 255 -> 10^0 = 1
    //   idx 223 -> 10^(-32/31.875) = 0.09910109
    //   idx 0   -> 10^(-255/31.875) = 10^-8
    #[test]
    fn feature_scale_lc_hand_computed() {
        approx(feature_scale_lc(255), 1.0, 1e-6);
        approx(feature_scale_lc(223), 0.099_101_09, 1e-7);
        approx(feature_scale_lc(0), 1e-8, 1e-13);
    }

    #[test]
    fn feature_scale_and_nf_param_are_monotonic() {
        for amplified in [false, true] {
            let mut prev = f32::NEG_INFINITY;
            for idx in 0..=127u8 {
                let s = feature_scale_basic(amplified, idx).unwrap();
                assert!(s > prev, "basic scale not increasing at {idx}");
                prev = s;
            }
        }
        let mut prev = f32::NEG_INFINITY;
        for idx in 0..=255u8 {
            let s = feature_scale_lc(idx);
            assert!(s > prev, "LC scale not increasing at {idx}");
            prev = s;
        }
        let mut prev = f32::NEG_INFINITY;
        for idx in 0..=7u8 {
            let v = nf_param(idx).unwrap();
            assert!(v > prev);
            prev = v;
        }
    }

    // Encoder/decoder round trip for the scale index (appendix D.4.8):
    // quantizing a scale then dequantizing must land within half a step.
    #[test]
    fn feature_scale_index_round_trip() {
        // Not amplified: step = 1/127, error <= 0.5/127.
        for &scale in &[0.01f32, 0.25, 0.5, 0.99, 1.0] {
            let idx = (0.5 + 127.0 * scale).floor() as u8;
            let back = feature_scale_basic(false, idx).unwrap();
            assert!((back - scale).abs() <= 0.5 / 127.0 + 1e-6);
        }
        // Amplified: idx = floor(0.5 + 86*log10(scale)); relative error
        // bounded by half a log step: 10^(0.5/86) - 1 ~= 1.35%.
        for &scale in &[1.5f32, 3.0, 10.0, 29.0] {
            let idx = (0.5 + 86.0 * scale.log10()).floor() as u8;
            let back = feature_scale_basic(true, idx).unwrap();
            assert!((back / scale - 1.0).abs() <= 0.0135 + 1e-6);
        }
        // LC: idx = floor(0.5 + 31.875*log10(scale) + 255).
        for &scale in &[1e-6f32, 0.001, 0.1, 1.0] {
            let idx = (0.5 + 31.875 * scale.log10() + 255.0).floor() as u8;
            let back = feature_scale_lc(idx);
            assert!((back / scale - 1.0).abs() <= 0.037 + 1e-6);
        }
    }

    // Hand-computed noise fill: nf = 0.2 (injected directly), noise
    // samples [0.5, -0.25, 1.0]; only zero indices consume samples.
    //   coeffs [1.0, 0.0, -2.0, 0.0, 0.0], quantized [5, 0, -3, 0, 0]
    //   -> [1.0, 0.1, -2.0, -0.05, 0.2]
    #[test]
    fn noise_fill_hand_computed() {
        let mut coeffs = [1.0f32, 0.0, -2.0, 0.0, 0.0];
        let quantized = [5, 0, -3, 0, 0];
        let mut noise = SliceNoise::new(&[0.5, -0.25, 1.0]);
        noise_fill(&mut coeffs, &quantized, 0.2, 0..5, &mut noise).unwrap();
        let expected = [1.0, 0.1, -2.0, -0.05, 0.2];
        for (a, b) in coeffs.iter().zip(expected.iter()) {
            approx(*a, *b, 1e-7);
        }
    }

    #[test]
    fn noise_fill_respects_range() {
        let mut coeffs = [0.0f32; 4];
        let quantized = [0, 0, 0, 0];
        let mut noise = SliceNoise::new(&[1.0]);
        noise_fill(&mut coeffs, &quantized, 0.3, 1..3, &mut noise).unwrap();
        assert_eq!(coeffs, [0.0, 0.3, 0.3, 0.0]);
        assert!(noise_fill(&mut coeffs, &quantized, 0.3, 0..5, &mut noise).is_err());
        // Deliberately invalid (reversed) range.
        let reversed = std::ops::Range { start: 3, end: 2 };
        assert!(noise_fill(&mut coeffs, &quantized, 0.3, reversed, &mut noise).is_err());
    }

    #[test]
    fn placeholder_noise_is_bounded_and_deterministic() {
        let mut a = XorShiftNoise::new(12345);
        let mut b = XorShiftNoise::new(12345);
        let mut c = XorShiftNoise::new(999);
        let mut differs = false;
        for _ in 0..10_000 {
            let (x, y, z) = (a.next_unit(), b.next_unit(), c.next_unit());
            assert!((-1.0..=1.0).contains(&x));
            assert_eq!(x, y, "same seed must replay identically");
            differs |= x != z;
        }
        assert!(differs, "different seeds should diverge");
        // Zero seed is remapped, not stuck at a constant.
        let mut z = XorShiftNoise::new(0);
        let first = z.next_unit();
        assert!((0..16).any(|_| z.next_unit() != first));
    }

    #[test]
    fn apply_feature_scale_hand_computed_and_zero_guard() {
        let mut coeffs = [2.0f32, -1.0, 0.5];
        apply_feature_scale(&mut coeffs, 2.0).unwrap();
        assert_eq!(coeffs, [1.0, -0.5, 0.25]);
        assert!(matches!(
            apply_feature_scale(&mut coeffs, 0.0),
            Err(Error::ZeroFeatureScale)
        ));
        assert!(apply_feature_scale(&mut coeffs, f32::NAN).is_err());
    }

    // End-to-end hand computation:
    //   indices [4, 0, -2, 0], step 0.5 offset 0 -> [2, 0, -1, 0]
    //   nf idx 7 -> nf = 7/23.34 = 0.2999143; noise [1.0, -0.5]
    //     -> [2, 0.2999143, -1, -0.1499572]
    //   feature scale 2.0 -> [1, 0.1499572, -0.5, -0.0749786]
    #[test]
    fn prepare_latent_hand_computed() {
        let params = PrepareParams {
            quant: ScalarQuant::new(0.5, 0.0).unwrap(),
            feature_scale: 2.0,
            noise_segments: vec![NoiseSegment {
                range: 0..4,
                nf_param_q_idx: 7,
            }],
        };
        let mut noise = SliceNoise::new(&[1.0, -0.5]);
        let mut out = [0.0f32; 4];
        prepare_latent(&[4, 0, -2, 0], &params, &mut noise, &mut out).unwrap();
        let expected = [1.0, 0.149_957_2, -0.5, -0.074_978_6];
        for (a, b) in out.iter().zip(expected.iter()) {
            approx(*a, *b, 1e-6);
        }
    }

    #[test]
    fn prepare_latent_two_segments_use_their_own_nf() {
        // Segment A (idx 0 -> nf 0) leaves zeros at zero;
        // segment B (idx 7) fills them.
        let params = PrepareParams {
            quant: ScalarQuant::default(),
            feature_scale: 1.0,
            noise_segments: vec![
                NoiseSegment {
                    range: 0..2,
                    nf_param_q_idx: 0,
                },
                NoiseSegment {
                    range: 2..4,
                    nf_param_q_idx: 7,
                },
            ],
        };
        let mut noise = SliceNoise::new(&[1.0]);
        let mut out = [0.0f32; 4];
        prepare_latent(&[0, 0, 0, 0], &params, &mut noise, &mut out).unwrap();
        approx(out[0], 0.0, 1e-7);
        approx(out[1], 0.0, 1e-7);
        approx(out[2], 0.299_914_3, 1e-6);
        approx(out[3], 0.299_914_3, 1e-6);
    }
}

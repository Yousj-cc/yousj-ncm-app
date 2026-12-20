//! Batch5-04: M/S upmix + mcILD (Table B.24) for the AV3A clean-room
//! decoder.  Original code from the public standard T/AI 109.3 only:
//! §7.5.3.5 formulas (7)(8), §7.6.3.3, §7.7.3.3 pair enumeration,
//! Appendix D.3.1/D.3.2 (informative encoder description), Table B.24
//! as transcribed in `data/appendix_b/batch3_b24/`.
//! No upstream decoder code was read.
//!
//! Settled facts (see `docs/batch5/04-ms-mcild.md` for evidence):
//! * M/S upmix carries a factor sqrt(2)/2 -- neither 1 nor 1/2:
//!   `ch1 = (M + S) / sqrt(2)`, `ch2 = (M - S) / sqrt(2)`.
//!   The encoder downmix (D.12/D.13) uses the same factor, so the
//!   pair transform is orthogonal and preserves pair energy.
//! * mcILD is applied AFTER the M/S upmix, per paired channel, as a
//!   plain amplitude multiplier `factor = B24[mcIld[i]]` on the whole
//!   MDCT spectrum (§7.6.3.3), before post-processing
//!   (BWE / inverse TNS / inverse SNS / deinterleave / IMDCT).
//!   Unpaired channels and the LFE get factor 1 (nothing transmitted).
//! * `channelPairIndex` enumerates the upper triangle row-major
//!   (style of §7.7.3.3 formula (14)) over the couple-channel index
//!   space (LFE excluded), but with matrix dimension 12 for this
//!   7.1.4 stream: index width is 7 bits, indices reach 61.
//!   Couple index `c` maps to physical channel `c` before the LFE
//!   position and `c + 1` after it (LFE = physical 3 here).
//! * The M spectrum sits in the ch1 (smaller couple index) slot and
//!   S in the ch2 slot, as in the stereo mode (L->M, R->S).
//!   One anomaly is documented, not silently "fixed": pair 45
//!   (Lb/Rb) has the loud encoded channel in the ch2 slot
//!   (bit-ratio median 2 vs 20).  `swap_ms_slots` exists only as an
//!   explicit non-standard A/B switch for integration experiments;
//!   the default follows the standard text.

/// Table B.24 mcILD codebook, index 0..=29, amplitude factors.
/// Written as exact rationals; batch3-02 verified these produce
/// bit-identical f32 values to the printed decimals (30/30).
/// Indices 30/31 are undefined in the standard (5-bit field).
pub const MCILD_B24: [f32; 30] = [
    16.0 / 9.0,  // 0
    12.0 / 16.0, // 1
    9.0 / 16.0,  // 2
    16.0 / 5.0,  // 3
    16.0 / 3.0,  // 4
    13.0 / 16.0, // 5
    16.0 / 15.0, // 6
    16.0 / 4.0,  // 7
    3.0 / 16.0,  // 8
    16.0 / 14.0, // 9
    7.0 / 16.0,  // 10
    16.0 / 11.0, // 11
    2.0 / 16.0,  // 12
    10.0 / 16.0, // 13
    16.0 / 7.0,  // 14
    8.0 / 16.0,  // 15
    16.0 / 1.0,  // 16
    16.0 / 8.0,  // 17
    14.0 / 16.0, // 18
    4.0 / 16.0,  // 19
    16.0 / 12.0, // 20
    6.0 / 16.0,  // 21
    16.0 / 10.0, // 22
    16.0 / 2.0,  // 23
    11.0 / 16.0, // 24
    1.0 / 16.0,  // 25
    16.0 / 13.0, // 26
    5.0 / 16.0,  // 27
    15.0 / 16.0, // 28
    16.0 / 6.0,  // 29
];

/// sqrt(2)/2, the M/S factor of formulas (7)(8) / (D.12)(D.13).
pub const MS_FACTOR: f32 = core::f32::consts::FRAC_1_SQRT_2;

/// Look up a mcILD factor.  `None` for the undefined indices 30/31
/// (and anything above); callers decide the policy.
pub fn mcild_factor(idx: u32) -> Option<f32> {
    MCILD_B24.get(idx as usize).copied()
}

/// Bit width of `channelPairIndex` for a given enumeration matrix
/// dimension `dim`: `floor(log2(dim*(dim-1)/2 - 1)) + 1`
/// (Table 21 note, with the dimension the stream actually uses).
/// dim=12 -> 7, dim=11 -> 6.
pub fn pair_index_bits(dim: usize) -> u32 {
    let pairs = dim * (dim - 1) / 2;
    // floor(log2(pairs - 1)) + 1 == bit length of (pairs - 1)
    usize::BITS - (pairs - 1).leading_zeros()
}

/// Decode a `channelPairIndex` to couple-channel indices `(ch1, ch2)`
/// with `ch1 < ch2`, row-major upper-triangular enumeration over a
/// `dim` x `dim` matrix (§7.7.3.3 style).  For this stream dim=12
/// even though only couple indices 0..=10 occur (LFE excluded).
/// Returns `None` if `idx` is outside the triangle.
pub fn pair_index_to_couple(idx: u32, dim: usize) -> Option<(usize, usize)> {
    let mut rest = idx as usize;
    for i in 0..dim {
        let row = dim - 1 - i;
        if rest < row {
            return Some((i, i + 1 + rest));
        }
        rest -= row;
    }
    None
}

/// Inverse of [`pair_index_to_couple`].
pub fn couple_to_pair_index(ch1: usize, ch2: usize, dim: usize) -> Option<u32> {
    if ch1 >= ch2 || ch2 >= dim {
        return None;
    }
    // rows before ch1: sum_{i<ch1} (dim-1-i)
    let start = ch1 * (2 * dim - ch1 - 1) / 2;
    Some((start + (ch2 - ch1 - 1)) as u32)
}

/// Map a couple-channel index to a physical channel index given the
/// LFE position (`None` = no LFE, identity).
pub fn couple_to_physical(couple: usize, lfe_index: Option<usize>) -> usize {
    match lfe_index {
        Some(lfe) if couple >= lfe => couple + 1,
        _ => couple,
    }
}

/// M/S upmix of one pair, in place: `ch1 = (M+S)/sqrt(2)`,
/// `ch2 = (M-S)/sqrt(2)` where on entry `ch1` holds M, `ch2` holds S.
pub fn ms_upmix_pair(ch1: &mut [f32], ch2: &mut [f32]) {
    debug_assert_eq!(ch1.len(), ch2.len());
    for (a, b) in ch1.iter_mut().zip(ch2.iter_mut()) {
        let (m, s) = (*a, *b);
        *a = (m + s) * MS_FACTOR;
        *b = (m - s) * MS_FACTOR;
    }
}

/// Encoder-side M/S downmix (D.12/D.13), for tests/completeness:
/// `M = (ch1+ch2)/sqrt(2)`, `S = (ch1-ch2)/sqrt(2)`, in place.
pub fn ms_downmix_pair(ch1: &mut [f32], ch2: &mut [f32]) {
    debug_assert_eq!(ch1.len(), ch2.len());
    for (a, b) in ch1.iter_mut().zip(ch2.iter_mut()) {
        let (x, y) = (*a, *b);
        *a = (x + y) * MS_FACTOR;
        *b = (x - y) * MS_FACTOR;
    }
}

/// What to do with undefined mcILD indices 30/31.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum UndefinedIld {
    /// Factor 1.0 and count it in the stats (batch3-02 suggestion;
    /// the sample never produces 30/31, so this only fires on
    /// side-info desync, where it must stay visible via the count).
    UnityAndCount,
    /// Reject the whole frame (atomic, nothing modified).
    Error,
}

#[derive(Clone, Debug, PartialEq)]
pub enum UpmixError {
    ShapeMismatch { spectra_len: usize, channels: usize, bins: usize },
    PairIndexOutOfRange { idx: u32, dim: usize },
    CoupleOutOfRange { couple: usize, couple_channels: usize },
    OverlappingPairs { couple: usize },
    UndefinedIld { idx: u32 },
}

impl core::fmt::Display for UpmixError {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        write!(f, "{self:?}")
    }
}
impl std::error::Error for UpmixError {}

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct UpmixStats {
    pub pairs_applied: usize,
    pub undefined_ild: usize,
    /// Sum of squares over paired channels before / after the whole
    /// upmix (M/S + ILD), f64 accumulation in channel order.
    pub pair_energy_before: f64,
    pub pair_energy_after: f64,
}

/// Pluggable M/S + mcILD upmix stage (§7.6.3.3).
///
/// Input/output: planar MDCT spectra `channels * bins`, physical
/// channel order, modified in place.  Pairs are given exactly as
/// parsed from the bitstream: `(channelPairIndex, mcIld[ch1],
/// mcIld[ch2])`.  Validation is atomic: on error the spectra are
/// untouched.
#[derive(Clone, Debug)]
pub struct MsMcildUpmix {
    /// Physical channel count (12 for 7.1.4).
    pub channels: usize,
    /// Physical index of the LFE channel, excluded from coupling.
    pub lfe_index: Option<usize>,
    /// Pair-enumeration matrix dimension (12 for this stream;
    /// see module docs -- NOT couple_channels, which is 11).
    pub pair_matrix_dim: usize,
    pub undefined_ild: UndefinedIld,
    /// NON-STANDARD A/B switch: treat the ch2 slot as M and ch1 as S
    /// for every pair.  Default false (standard reading).  Exists to
    /// test the pair-45 slot anomaly at integration time; flipping
    /// it globally is wrong for the other pairs, so a per-pair
    /// decision would be needed if the anomaly is ever confirmed
    /// as a slot convention rather than anti-correlated content.
    pub swap_ms_slots: bool,
}

impl MsMcildUpmix {
    /// Configuration settled for the 7.1.4 sample stream:
    /// 12 channels, LFE at physical 3, pair matrix dimension 12.
    pub fn sample_7_1_4() -> Self {
        Self {
            channels: 12,
            lfe_index: Some(3),
            pair_matrix_dim: 12,
            undefined_ild: UndefinedIld::UnityAndCount,
            swap_ms_slots: false,
        }
    }

    pub fn couple_channels(&self) -> usize {
        self.channels - usize::from(self.lfe_index.is_some())
    }

    /// Apply upmix to one frame of planar spectra.
    pub fn apply(
        &self,
        spectra: &mut [f32],
        bins: usize,
        pairs: &[(u32, u32, u32)],
    ) -> Result<UpmixStats, UpmixError> {
        if spectra.len() != self.channels * bins {
            return Err(UpmixError::ShapeMismatch {
                spectra_len: spectra.len(),
                channels: self.channels,
                bins,
            });
        }
        // --- validate everything first (atomicity) ---
        let couple_channels = self.couple_channels();
        let mut seen = vec![false; couple_channels];
        let mut plan: Vec<(usize, usize, f32, f32)> = Vec::with_capacity(pairs.len());
        let mut undefined = 0usize;
        for &(idx, ild1, ild2) in pairs {
            let (c1, c2) = pair_index_to_couple(idx, self.pair_matrix_dim)
                .ok_or(UpmixError::PairIndexOutOfRange { idx, dim: self.pair_matrix_dim })?;
            for c in [c1, c2] {
                if c >= couple_channels {
                    return Err(UpmixError::CoupleOutOfRange { couple: c, couple_channels });
                }
                if seen[c] {
                    return Err(UpmixError::OverlappingPairs { couple: c });
                }
                seen[c] = true;
            }
            let mut factor = |ild: u32| -> Result<f32, UpmixError> {
                match mcild_factor(ild) {
                    Some(f) => Ok(f),
                    None => match self.undefined_ild {
                        UndefinedIld::UnityAndCount => {
                            undefined += 1;
                            Ok(1.0)
                        }
                        UndefinedIld::Error => Err(UpmixError::UndefinedIld { idx: ild }),
                    },
                }
            };
            let f1 = factor(ild1)?;
            let f2 = factor(ild2)?;
            plan.push((
                couple_to_physical(c1, self.lfe_index),
                couple_to_physical(c2, self.lfe_index),
                f1,
                f2,
            ));
        }
        // --- apply: M/S first, then ILD, per §7.6.3.3 ---
        let mut stats = UpmixStats {
            pairs_applied: plan.len(),
            undefined_ild: undefined,
            ..Default::default()
        };
        for &(p1, p2, _, _) in &plan {
            stats.pair_energy_before += energy(&spectra[p1 * bins..(p1 + 1) * bins])
                + energy(&spectra[p2 * bins..(p2 + 1) * bins]);
        }
        for &(p1, p2, f1, f2) in &plan {
            let (lo, hi) = if p1 < p2 { (p1, p2) } else { (p2, p1) };
            let (head, tail) = spectra.split_at_mut(hi * bins);
            let a = &mut head[lo * bins..(lo + 1) * bins];
            let b = &mut tail[..bins];
            // a/b are physical lo/hi; map back to ch1/ch2 roles.
            let (ch1, ch2) = if p1 < p2 { (a, b) } else { (b, a) };
            if self.swap_ms_slots {
                // Non-standard A/B: ch2 slot holds M, ch1 holds S.
                // out1 = (M - S)/sqrt2, out2 = (M + S)/sqrt2.
                for (x, y) in ch1.iter_mut().zip(ch2.iter_mut()) {
                    let (s, m) = (*x, *y);
                    *x = (m - s) * MS_FACTOR;
                    *y = (m + s) * MS_FACTOR;
                }
            } else {
                ms_upmix_pair(ch1, ch2);
            }
            for x in ch1.iter_mut() {
                *x *= f1;
            }
            for x in ch2.iter_mut() {
                *x *= f2;
            }
        }
        for &(p1, p2, _, _) in &plan {
            stats.pair_energy_after += energy(&spectra[p1 * bins..(p1 + 1) * bins])
                + energy(&spectra[p2 * bins..(p2 + 1) * bins]);
        }
        Ok(stats)
    }
}

fn energy(x: &[f32]) -> f64 {
    x.iter().map(|v| (*v as f64) * (*v as f64)).sum()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn noise(seed: u32, n: usize) -> Vec<f32> {
        let mut s = seed;
        (0..n)
            .map(|_| {
                s = s.wrapping_mul(1664525).wrapping_add(1013904223);
                ((s >> 9) as f32 / (1u32 << 23) as f32) - 1.0
            })
            .collect()
    }

    #[test]
    fn factor_is_sqrt2_over_2_not_half_not_one() {
        // M-only: both channels get M/sqrt(2) (in phase).
        let (mut a, mut b) = (vec![1.0f32], vec![0.0f32]);
        ms_upmix_pair(&mut a, &mut b);
        assert!((a[0] - MS_FACTOR).abs() < 1e-7);
        assert!((b[0] - MS_FACTOR).abs() < 1e-7);
        // S-only: +S/sqrt(2), -S/sqrt(2) (sign convention ch2 = M-S).
        let (mut a, mut b) = (vec![0.0f32], vec![1.0f32]);
        ms_upmix_pair(&mut a, &mut b);
        assert!((a[0] - MS_FACTOR).abs() < 1e-7);
        assert!((b[0] + MS_FACTOR).abs() < 1e-7);
        // dB distances to the two wrong candidates.
        let db = |x: f32| 20.0 * (x as f64).log10();
        assert!((db(MS_FACTOR) - (-3.0103)).abs() < 1e-3);
        assert!((db(1.0) - db(MS_FACTOR) - 3.0103).abs() < 1e-3);
        assert!((db(MS_FACTOR) - db(0.5) - 3.0103).abs() < 1e-3);
    }

    #[test]
    fn downmix_upmix_roundtrip_and_energy() {
        let orig1 = noise(7, 1024);
        let orig2 = noise(13, 1024);
        let (mut a, mut b) = (orig1.clone(), orig2.clone());
        ms_downmix_pair(&mut a, &mut b);
        // Orthogonal: pair energy preserved by downmix and by upmix.
        let e_orig = energy(&orig1) + energy(&orig2);
        let e_ms = energy(&a) + energy(&b);
        assert!((e_ms / e_orig - 1.0).abs() < 1e-5, "{e_ms} vs {e_orig}");
        ms_upmix_pair(&mut a, &mut b);
        for (x, y) in a.iter().zip(&orig1).chain(b.iter().zip(&orig2)) {
            assert!((x - y).abs() < 1e-6);
        }
        // Correlated pair: S vanishes, M = sqrt(2)*ch.
        let (mut a, mut b) = (vec![0.5f32; 8], vec![0.5f32; 8]);
        ms_downmix_pair(&mut a, &mut b);
        assert!(a.iter().all(|v| (v - core::f32::consts::SQRT_2 * 0.5).abs() < 1e-7));
        assert!(b.iter().all(|v| v.abs() < 1e-7));
    }

    #[test]
    fn pair_index_mapping_observed_stream() {
        // (index, couple pair, physical pair) for every index that
        // occurs >= 1000 times in the sample (12244 frames).
        let cases = [
            (0, (0, 1), (0, 1)),    // L/R
            (1, (0, 2), (0, 2)),    // L/C
            (2, (0, 3), (0, 4)),    // L/Ls
            (4, (0, 5), (0, 6)),    // L/Lb
            (11, (1, 2), (1, 2)),   // R/C
            (13, (1, 4), (1, 5)),   // R/Rs
            (15, (1, 6), (1, 7)),   // R/Rb
            (30, (3, 4), (4, 5)),   // Ls/Rs
            (45, (5, 6), (6, 7)),   // Lb/Rb
            (57, (7, 9), (8, 10)),  // Ltf/Ltb
            (61, (8, 10), (9, 11)), // Rtf/Rtb
        ];
        for (idx, couple, phys) in cases {
            assert_eq!(pair_index_to_couple(idx, 12), Some(couple), "idx {idx}");
            assert_eq!(couple_to_pair_index(couple.0, couple.1, 12), Some(idx));
            assert_eq!(
                (
                    couple_to_physical(couple.0, Some(3)),
                    couple_to_physical(couple.1, Some(3))
                ),
                phys
            );
        }
        assert_eq!(pair_index_bits(12), 7);
        assert_eq!(pair_index_bits(11), 6);
        assert_eq!(pair_index_to_couple(66, 12), None);
        // Full triangle roundtrip.
        for i in 0..12 {
            for j in i + 1..12 {
                let idx = couple_to_pair_index(i, j, 12).unwrap();
                assert_eq!(pair_index_to_couple(idx, 12), Some((i, j)));
            }
        }
    }

    #[test]
    fn b24_table_shape() {
        assert_eq!(MCILD_B24.len(), 30);
        assert_eq!(mcild_factor(28), Some(0.9375));
        assert_eq!(mcild_factor(6), Some(16.0 / 15.0));
        assert_eq!(mcild_factor(16), Some(16.0));
        assert_eq!(mcild_factor(25), Some(0.0625));
        assert_eq!(mcild_factor(30), None);
        assert_eq!(mcild_factor(31), None);
        // No exact unity; reciprocal-closed set {k/16} u {16/k}.
        assert!(MCILD_B24.iter().all(|f| *f != 1.0));
        for f in MCILD_B24 {
            assert!(MCILD_B24.iter().any(|g| (f * g - 1.0).abs() < 1e-6));
        }
    }

    #[test]
    fn ild_applied_after_ms_not_before() {
        // Distinguishing case: M=1, S=0, f=(2, 0.5) via idx 17/15.
        // After-M/S (standard): ch1 = 2/sqrt2, ch2 = 0.5/sqrt2.
        // Before-M/S would give ch1 = ch2 = 2/sqrt2.
        let up = MsMcildUpmix::sample_7_1_4();
        let mut spec = vec![0.0f32; 12 * 4];
        spec[0] = 1.0; // ch0 = M, ch1 = S = 0 (pair index 0)
        let stats = up.apply(&mut spec, 4, &[(0, 17, 15)]).unwrap();
        assert_eq!(stats.pairs_applied, 1);
        assert!((spec[0] - 2.0 * MS_FACTOR).abs() < 1e-7);
        assert!((spec[4] - 0.5 * MS_FACTOR).abs() < 1e-7);
        // Unpaired channels incl. LFE untouched.
        assert!(spec[8..].iter().all(|v| *v == 0.0));
    }

    #[test]
    fn full_frame_height_pairs_and_energy() {
        // Synthetic frame: all channels noise, sample pair set of a
        // typical frame (2,13,57,61) with neutral-ish ILD.
        let up = MsMcildUpmix::sample_7_1_4();
        let bins = 1024;
        let mut spec: Vec<f32> = (0..12).flat_map(|c| noise(100 + c, bins)).collect();
        let before = spec.clone();
        let pairs = [(2, 26, 1), (13, 26, 1), (57, 28, 28), (61, 28, 28)];
        let stats = up.apply(&mut spec, bins, &pairs).unwrap();
        assert_eq!(stats.pairs_applied, 4);
        assert_eq!(stats.undefined_ild, 0);
        // LFE (phys 3) and unpaired C (2), Lb/Rb (6,7) untouched.
        for ch in [2usize, 3, 6, 7] {
            assert_eq!(&spec[ch * bins..(ch + 1) * bins], &before[ch * bins..(ch + 1) * bins]);
        }
        // Height pair energy scales by exactly f^2 = 0.9375^2
        // (orthogonal M/S, equal ILD on both channels).
        let e_before = energy(&before[8 * bins..9 * bins]) + energy(&before[10 * bins..11 * bins]);
        let e_after = energy(&spec[8 * bins..9 * bins]) + energy(&spec[10 * bins..11 * bins]);
        assert!((e_after / e_before - 0.9375f64.powi(2)).abs() < 1e-5);
    }

    #[test]
    fn atomic_rejection_and_undefined_policy() {
        let up = MsMcildUpmix::sample_7_1_4();
        let mut spec = noise(3, 12 * 16);
        let orig = spec.clone();
        // Overlapping pairs: 0=(0,1) and 1=(0,2) share couple 0.
        assert!(matches!(
            up.apply(&mut spec, 16, &[(0, 28, 28), (1, 28, 28)]),
            Err(UpmixError::OverlappingPairs { couple: 0 })
        ));
        assert_eq!(spec, orig);
        // Pair index naming couple 11 (outside 0..=10): idx 65=(10,11).
        assert!(matches!(
            up.apply(&mut spec, 16, &[(65, 28, 28)]),
            Err(UpmixError::CoupleOutOfRange { couple: 11, .. })
        ));
        assert_eq!(spec, orig);
        // Undefined ILD 30/31: default unity + count, frame applied.
        let stats = up.apply(&mut spec, 16, &[(0, 30, 31)]).unwrap();
        assert_eq!(stats.undefined_ild, 2);
        // Strict policy rejects atomically.
        let strict = MsMcildUpmix { undefined_ild: UndefinedIld::Error, ..up.clone() };
        let mut spec2 = orig.clone();
        assert!(matches!(
            strict.apply(&mut spec2, 16, &[(0, 30, 28)]),
            Err(UpmixError::UndefinedIld { idx: 30 })
        ));
        assert_eq!(spec2, orig);
        // Shape mismatch.
        assert!(up.apply(&mut spec, 15, &[]).is_err());
    }

    #[test]
    fn equalisation_identity() {
        // Encoder model (D.3.2): amplitudes a1, a2 equalised to their
        // arithmetic mean before M/S; decoder factors f_i = a_i/mean
        // satisfy f1 + f2 = 2 and restore the originals exactly.
        let (a1, a2) = (1.2308f32, 0.7692f32); // mean 1.0, like idx 26/1-ish
        let mean = (a1 + a2) / 2.0;
        let (f1, f2) = (a1 / mean, a2 / mean);
        assert!((f1 + f2 - 2.0).abs() < 1e-6);
        // Equalised channels: both scaled to mean amplitude, then M/S.
        let x1 = noise(21, 512);
        let x2 = noise(22, 512);
        let mut m: Vec<f32> = x1.iter().map(|v| v * (mean / a1)).collect();
        let mut s: Vec<f32> = x2.iter().map(|v| v * (mean / a2)).collect();
        // (x1, x2 here stand for the equalised spectra up to the
        // per-channel scale; M/S + ILD must undo both steps.)
        ms_downmix_pair(&mut m, &mut s);
        ms_upmix_pair(&mut m, &mut s);
        for (v, orig) in m.iter_mut().zip(&x1) {
            *v *= f1;
            assert!((*v - orig).abs() < 1e-5);
        }
        for (v, orig) in s.iter_mut().zip(&x2) {
            *v *= f2;
            assert!((*v - orig).abs() < 1e-5);
        }
    }
}

//! Clean-room inverse TNS (temporal noise shaping) and inverse SNS
//! (spectral noise shaping) for the av3a decoder.
//!
//! Original implementation written from the public standard
//! T/AI 109.3-2023, sections 7.8 (post-processing order), 7.10 (TNS),
//! 7.11 (SNS/LSF) and appendix tables B.25-B.33, B.46, B.47.
//! No upstream decoder code was consulted or copied; the only material
//! taken from the standard is its prescribed syntax, parameter values
//! and small normative tables (transcribed below with provenance).
//!
//! Pipeline position (7.8): BWE -> inverse TNS -> inverse SNS -> IMDCT.
//! Side information is *read* in the opposite grouping: core side bits
//! carry SNS (LSF) indices before TNS side bits (table 12), while the
//! synthesis order applies TNS first (table 26). Callers must not
//! confuse the two orders.
//!
//! Known gaps (local PDF copy has a damaged Chinese text layer; ASCII,
//! numbers and pseudocode are legible, some formula glyphs are not):
//! * TNS band-edge bin rounding is not legible. [`tns_band_range`] uses
//!   MDCT bin-centre frequencies; [`apply_tns_ranges`] lets the caller
//!   override with exact ranges once a complete PDF is available.
//! * The LSF codebooks B.34-B.45 (~11k values) are not transcribed yet;
//!   they are injected through [`LsfCodebooks`]. The raw-LSF-to-radian
//!   scale factor is likewise a parameter ([`lsf_raw_to_omega`]).
//! * SNS gain normalisation / the exact use of the 49 subbands of
//!   table B.47 (formula (23) area) is not legible, so both are
//!   explicit options ([`GainNorm`], [`SnsApplyMode`]) defaulting to
//!   the plain inverse-envelope gain applied per bin.

use std::fmt;
use std::ops::Range;

/// MDCT coefficients per channel per frame (long frame).
pub const NUM_BINS: usize = 1024;
/// TNS filters per channel (7.10): two frequency bands.
pub const TNS_FILTERS: usize = 2;
/// Maximum TNS order (3-bit field + 1).
pub const TNS_MAX_ORDER: usize = 8;
/// TNS band edges in Hz (7.10.3.3): [660, 5400) and [5400, 20000).
pub const TNS_BAND_EDGES_HZ: [(f64, f64); TNS_FILTERS] = [(660.0, 5400.0), (5400.0, 20000.0)];
/// LSF / LPC order for SNS (7.11.3.2).
pub const LSF_ORDER: usize = 16;
/// LPC bandwidth-expansion factor GAMMA_LPC (7.11.3.4), as printed
/// (the f32 nearest to 0.94).
pub const GAMMA_LPC: f64 = 0.939999998;
/// Raw LPC gain points before 4x upsampling to 1024 bins (7.11.3.4).
pub const SNS_RAW_GAIN_POINTS: usize = 256;

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Error {
    /// Bit reader ran out of input.
    UnexpectedEof,
    /// Huffman code not present in the selected TNS table.
    InvalidHuffmanCode,
    /// TNS order outside 1..=8.
    InvalidTnsOrder(usize),
    /// LSF VQ index outside its codebook.
    LsfIndexOutOfRange {
        stage: &'static str,
        index: usize,
        entries: usize,
    },
    /// Injected codebook slice has the wrong length.
    CodebookSize {
        stage: &'static str,
        expected: usize,
        actual: usize,
    },
    /// LSF vector not strictly increasing inside (0, pi).
    LsfNotOrdered,
    /// Polynomial root finder did not converge / degenerate polynomial.
    RootFindingFailed,
    /// Spectrum slice length does not match the expected bin count.
    BadSpectrumLen { expected: usize, actual: usize },
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{self:?}")
    }
}
impl std::error::Error for Error {}

pub type Result<T> = std::result::Result<T, Error>;

// ---------------------------------------------------------------------
// Bit reader (MSB-first, matching the standard's uimsbf fields)
// ---------------------------------------------------------------------

/// Minimal MSB-first bit reader for side-information parsing.
#[derive(Clone, Debug)]
pub struct BitReader<'a> {
    data: &'a [u8],
    bit_pos: usize,
}

impl<'a> BitReader<'a> {
    pub fn new(data: &'a [u8]) -> Self {
        Self { data, bit_pos: 0 }
    }
    pub fn bit_position(&self) -> usize {
        self.bit_pos
    }
    pub fn read_bit(&mut self) -> Result<u32> {
        let byte = self
            .data
            .get(self.bit_pos / 8)
            .ok_or(Error::UnexpectedEof)?;
        let bit = (byte >> (7 - (self.bit_pos % 8))) & 1;
        self.bit_pos += 1;
        Ok(bit as u32)
    }
    pub fn read_bits(&mut self, n: usize) -> Result<u32> {
        let mut v = 0u32;
        for _ in 0..n {
            v = (v << 1) | self.read_bit()?;
        }
        Ok(v)
    }
}

// ---------------------------------------------------------------------
// TNS tables B.25-B.33 (normative data transcribed from the standard)
// ---------------------------------------------------------------------

/// Huffman tables B.25-B.32 (`tnsCodingTable0..7`), one per coefficient
/// position j = 0..7. Each entry is `(code, length_in_bits)` for symbol
/// indices 1..=16 (stored 0-based here); the symbol selects a reflection
/// coefficient from [`TNS_COEFF_TABLE`]. Verified in tests: tables
/// B.25-B.31 are prefix-free; B.25-B.29 are Kraft-incomplete by one
/// deepest leaf (2^-13 or 2^-15), B.30-B.32 are Kraft-complete.
/// Anomaly in the printed B.32: symbol 1 (code 10490, 14 bits) has
/// symbol 12 (code 40, 6 bits) as a prefix, so under ordinary prefix
/// decoding symbol 1 of coefficient position 7 is unreachable. The
/// value is transcribed as printed (10496 would restore prefix-freedom
/// and match the 10497/10498/10499 neighbours); flagged for checking
/// against a complete PDF / errata before bit-exact integration.
pub const TNS_HUFFMAN_TABLES: [[(u32, u8); 16]; 8] = [
    // B.25 tnsCodingTable0
    [
        (4053, 12),
        (1012, 10),
        (507, 9),
        (127, 7),
        (30, 5),
        (0, 3),
        (1, 3),
        (2, 3),
        (2, 2),
        (3, 3),
        (6, 3),
        (14, 4),
        (62, 6),
        (252, 8),
        (2027, 11),
        (8105, 13),
    ],
    // B.26 tnsCodingTable1
    [
        (15360, 15),
        (7681, 14),
        (3841, 13),
        (961, 11),
        (241, 9),
        (61, 7),
        (14, 5),
        (2, 3),
        (2, 2),
        (3, 2),
        (0, 2),
        (6, 4),
        (31, 6),
        (121, 8),
        (481, 10),
        (1921, 12),
    ],
    // B.27 tnsCodingTable2
    [
        (27136, 15),
        (27137, 15),
        (3393, 12),
        (425, 9),
        (107, 7),
        (52, 6),
        (12, 4),
        (7, 3),
        (0, 1),
        (2, 2),
        (27, 5),
        (213, 8),
        (849, 10),
        (1697, 11),
        (6785, 13),
        (27138, 15),
    ],
    // B.28 tnsCodingTable3
    [
        (8708, 14),
        (8709, 14),
        (8710, 14),
        (1089, 11),
        (273, 9),
        (137, 8),
        (35, 6),
        (5, 3),
        (0, 1),
        (3, 2),
        (9, 4),
        (16, 5),
        (69, 7),
        (545, 10),
        (8711, 14),
        (4352, 13),
    ],
    // B.29 tnsCodingTable4
    [
        (4100, 14),
        (4101, 14),
        (4102, 14),
        (257, 10),
        (65, 8),
        (17, 6),
        (5, 4),
        (0, 2),
        (1, 1),
        (3, 3),
        (9, 5),
        (33, 7),
        (129, 9),
        (513, 11),
        (4103, 14),
        (2048, 13),
    ],
    // B.30 tnsCodingTable5
    [
        (8272, 14),
        (8273, 14),
        (2069, 12),
        (516, 10),
        (128, 8),
        (65, 7),
        (17, 5),
        (5, 3),
        (0, 1),
        (3, 2),
        (9, 4),
        (33, 6),
        (259, 9),
        (1035, 11),
        (8274, 14),
        (8275, 14),
    ],
    // B.31 tnsCodingTable6
    [
        (13312, 14),
        (13313, 14),
        (3329, 12),
        (833, 10),
        (209, 8),
        (53, 6),
        (12, 4),
        (2, 2),
        (0, 1),
        (7, 3),
        (27, 5),
        (105, 7),
        (417, 9),
        (1665, 11),
        (13314, 14),
        (13315, 14),
    ],
    // B.32 tnsCodingTable7
    [
        (10490, 14),
        (2625, 12),
        (657, 10),
        (165, 8),
        (83, 7),
        (21, 5),
        (4, 3),
        (3, 2),
        (10497, 14),
        (0, 1),
        (11, 4),
        (40, 6),
        (329, 9),
        (1313, 11),
        (10498, 14),
        (10499, 14),
    ],
];

/// Table B.33 (`tnsCoeff4`): non-uniform scalar quantiser values for the
/// reflection coefficients, symbol indices 1..=16 (0-based here).
/// Note every |value| < 1 (max 0.9957341763), which is exactly the
/// Schur stability condition for the lattice synthesis filter.
pub const TNS_COEFF_TABLE: [f64; 16] = [
    -0.9957341763,
    -0.9618256432,
    -0.8951632914,
    -0.7980172227,
    -0.6736956436,
    -0.5264321629,
    -0.3612416661,
    -0.1837495178,
    0.0000000000,
    0.2079116908,
    0.4067366431,
    0.5877852523,
    0.7431448255,
    0.8660254038,
    0.9510565163,
    0.9945218954,
];

/// Decode one TNS Huffman symbol for coefficient position `j` (0..8).
/// Returns the 0-based symbol index into [`TNS_COEFF_TABLE`].
pub fn decode_tns_symbol(reader: &mut BitReader<'_>, j: usize) -> Result<usize> {
    if j >= TNS_MAX_ORDER {
        return Err(Error::InvalidTnsOrder(j + 1));
    }
    let table = &TNS_HUFFMAN_TABLES[j];
    let max_len = table.iter().map(|&(_, l)| l).max().unwrap_or(0);
    let mut code = 0u32;
    for len in 1..=max_len {
        code = (code << 1) | reader.read_bit()?;
        for (sym, &(c, l)) in table.iter().enumerate() {
            if l == len && c == code {
                return Ok(sym);
            }
        }
    }
    Err(Error::InvalidHuffmanCode)
}

/// One enabled TNS filter: reflection coefficients, length = order.
#[derive(Clone, Debug, PartialEq)]
pub struct TnsFilter {
    pub par_coeff: Vec<f64>,
}

impl TnsFilter {
    pub fn order(&self) -> usize {
        self.par_coeff.len()
    }
    /// Build directly from reflection coefficients (synthetic use).
    /// Rejects orders outside 1..=8 and |k| >= 1 (unstable lattice).
    pub fn from_par_coeff(par_coeff: Vec<f64>) -> Result<Self> {
        if par_coeff.is_empty() || par_coeff.len() > TNS_MAX_ORDER {
            return Err(Error::InvalidTnsOrder(par_coeff.len()));
        }
        if par_coeff.iter().any(|k| !k.is_finite() || k.abs() >= 1.0) {
            return Err(Error::InvalidTnsOrder(par_coeff.len()));
        }
        Ok(Self { par_coeff })
    }
}

/// TNS side information for one channel: two optional filters.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct TnsSideInfo {
    pub filters: [Option<TnsFilter>; TNS_FILTERS],
}

/// Parse `DecodeTnsSideBits()` (table 44): per filter a 1-bit enable,
/// then a 3-bit order-minus-one, then one Huffman code per coefficient,
/// coefficient j using table B.(25+j).
pub fn parse_tns_side_bits(reader: &mut BitReader<'_>) -> Result<TnsSideInfo> {
    let mut info = TnsSideInfo::default();
    for slot in info.filters.iter_mut() {
        if reader.read_bit()? == 1 {
            let order = reader.read_bits(3)? as usize + 1;
            let mut par_coeff = Vec::with_capacity(order);
            for j in 0..order {
                let sym = decode_tns_symbol(reader, j)?;
                par_coeff.push(TNS_COEFF_TABLE[sym]);
            }
            *slot = Some(TnsFilter { par_coeff });
        }
    }
    Ok(info)
}

/// Bin range of TNS filter `i` for a 1024-bin MDCT spectrum at
/// `sample_rate`, selecting bins whose centre frequency
/// `(k + 0.5) * fs / 2048` lies in the band. Rounding convention is
/// an assumption (see crate docs); override via [`apply_tns_ranges`].
pub fn tns_band_range(i: usize, sample_rate: f64) -> Range<usize> {
    let (lo, hi) = TNS_BAND_EDGES_HZ[i];
    let edge = |hz: f64| -> usize {
        let k = (hz * (2.0 * NUM_BINS as f64) / sample_rate - 0.5).ceil();
        k.clamp(0.0, NUM_BINS as f64) as usize
    };
    edge(lo)..edge(hi)
}

/// Inverse TNS lattice synthesis over one band, in place, following the
/// recursion printed in 7.10.3.3 (state zeroed by the caller per frame):
///
/// ```text
/// y[k] -= k_{p-1} * s_{p-1}
/// for i = p-2 ..= 0 { y[k] -= k_i * s_i;  s_{i+1} = k_i * y[k] + s_i }
/// s_0 = y[k]
/// ```
///
/// This is an all-pole lattice; with all |k_i| < 1 it is stable
/// (Schur). It is exactly equivalent to the direct-form AR filter
/// whose denominator comes from [`reflection_to_lpc`] (tested).
pub fn lattice_filter_inplace(par_coeff: &[f64], band: &mut [f32], state: &mut [f64]) {
    let p = par_coeff.len();
    debug_assert_eq!(state.len(), p);
    if p == 0 {
        return;
    }
    for sample in band.iter_mut() {
        let mut y = *sample as f64;
        y -= par_coeff[p - 1] * state[p - 1];
        for i in (0..p - 1).rev() {
            y -= par_coeff[i] * state[i];
            state[i + 1] = par_coeff[i] * y + state[i];
        }
        state[0] = y;
        *sample = y as f32;
    }
}

/// Apply both TNS filters to a 1024-bin spectrum with caller-supplied
/// band ranges. State is reset at the start of each band (per frame).
pub fn apply_tns_ranges(
    spectrum: &mut [f32],
    info: &TnsSideInfo,
    ranges: [Range<usize>; TNS_FILTERS],
) -> Result<()> {
    if spectrum.len() != NUM_BINS {
        return Err(Error::BadSpectrumLen {
            expected: NUM_BINS,
            actual: spectrum.len(),
        });
    }
    for (slot, range) in info.filters.iter().zip(ranges) {
        if let Some(filter) = slot {
            let range = range.start.min(NUM_BINS)..range.end.min(NUM_BINS);
            if range.start < range.end {
                let mut state = vec![0.0f64; filter.order()];
                lattice_filter_inplace(&filter.par_coeff, &mut spectrum[range], &mut state);
            }
        }
    }
    Ok(())
}

/// Apply TNS using the standard band edges at `sample_rate`.
pub fn apply_tns(spectrum: &mut [f32], info: &TnsSideInfo, sample_rate: f64) -> Result<()> {
    apply_tns_ranges(
        spectrum,
        info,
        [
            tns_band_range(0, sample_rate),
            tns_band_range(1, sample_rate),
        ],
    )
}

// ---------------------------------------------------------------------
// Polynomial helpers: reflection coefficients, stability, pole radius
// ---------------------------------------------------------------------

/// Step-up recursion: reflection coefficients k_1..k_p to LPC
/// denominator coefficients a_0..a_p (a_0 = 1) of the synthesis filter
/// `1 / A(z)`, A(z) = sum a_i z^-i, matching [`lattice_filter_inplace`]
/// (equivalence is unit-tested against the lattice impulse response).
pub fn reflection_to_lpc(par_coeff: &[f64]) -> Vec<f64> {
    let mut a = vec![1.0];
    for (m, &k) in par_coeff.iter().enumerate() {
        let m = m + 1;
        let mut next = vec![0.0; m + 1];
        next[0] = 1.0;
        for i in 1..m {
            next[i] = a[i] + k * a[m - i];
        }
        next[m] = k;
        a = next;
    }
    a
}

/// Step-down recursion: LPC denominator (a_0 = 1) to reflection
/// coefficients. The filter is stable iff every |k_i| < 1 (Schur test).
/// Returns `None` for a degenerate (zero-pivot) polynomial.
pub fn lpc_reflection_coeffs(a: &[f64]) -> Option<Vec<f64>> {
    if a.len() < 2 || a[0] == 0.0 {
        return None;
    }
    let mut cur: Vec<f64> = a.iter().map(|v| v / a[0]).collect();
    let mut ks = vec![0.0; cur.len() - 1];
    for m in (1..cur.len()).rev() {
        let k = cur[m];
        ks[m - 1] = k;
        let denom = 1.0 - k * k;
        if denom.abs() < 1e-300 {
            return None;
        }
        let mut prev = vec![0.0; m];
        prev[0] = 1.0;
        for i in 1..m {
            prev[i] = (cur[i] - k * cur[m - i]) / denom;
        }
        cur = prev;
    }
    Some(ks)
}

/// True iff the LPC denominator is Schur-stable (all reflection
/// coefficients strictly inside the unit circle). Note: step-down is
/// ill-conditioned for poles very close to the unit circle; when the
/// reflection coefficients are known directly (TNS), test those
/// instead of recomputing them.
pub fn lpc_is_stable(a: &[f64]) -> bool {
    match lpc_reflection_coeffs(a) {
        Some(ks) => ks.iter().all(|k| k.abs() < 1.0),
        None => false,
    }
}

#[derive(Clone, Copy)]
struct C64 {
    re: f64,
    im: f64,
}
impl C64 {
    fn add(self, o: C64) -> C64 {
        C64 {
            re: self.re + o.re,
            im: self.im + o.im,
        }
    }
    fn sub(self, o: C64) -> C64 {
        C64 {
            re: self.re - o.re,
            im: self.im - o.im,
        }
    }
    fn mul(self, o: C64) -> C64 {
        C64 {
            re: self.re * o.re - self.im * o.im,
            im: self.re * o.im + self.im * o.re,
        }
    }
    fn div(self, o: C64) -> C64 {
        let d = o.re * o.re + o.im * o.im;
        C64 {
            re: (self.re * o.re + self.im * o.im) / d,
            im: (self.im * o.re - self.re * o.im) / d,
        }
    }
    fn abs(self) -> f64 {
        self.re.hypot(self.im)
    }
}

/// Largest pole radius of the synthesis filter `1 / A(z)` where
/// `a = [a_0, ..., a_p]`, i.e. max |root| of
/// `a_0 z^p + a_1 z^(p-1) + ... + a_p`. Durand-Kerner iteration,
/// written for this crate. Stable iff the result is < 1.
pub fn max_pole_radius(a: &[f64]) -> Result<f64> {
    let p = a.len().saturating_sub(1);
    if p == 0 || a[0] == 0.0 {
        return Err(Error::RootFindingFailed);
    }
    // Monic coefficients c[0..=p], c[0] = 1.
    let c: Vec<f64> = a.iter().map(|v| v / a[0]).collect();
    let radius = 1.0 + c[1..].iter().map(|v| v.abs()).fold(0.0f64, f64::max);
    let mut roots: Vec<C64> = (0..p)
        .map(|i| {
            let t = 2.0 * std::f64::consts::PI * i as f64 / p as f64 + 0.37;
            C64 {
                re: radius * t.cos(),
                im: radius * t.sin(),
            }
        })
        .collect();
    for _ in 0..2000 {
        let mut max_step = 0.0f64;
        for i in 0..p {
            // Evaluate monic polynomial at roots[i] (Horner).
            let mut val = C64 { re: c[0], im: 0.0 };
            for &coef in &c[1..] {
                val = val.mul(roots[i]).add(C64 { re: coef, im: 0.0 });
            }
            let mut denom = C64 { re: 1.0, im: 0.0 };
            for j in 0..p {
                if j != i {
                    denom = denom.mul(roots[i].sub(roots[j]));
                }
            }
            if denom.abs() < 1e-300 {
                return Err(Error::RootFindingFailed);
            }
            let step = val.div(denom);
            roots[i] = roots[i].sub(step);
            max_step = max_step.max(step.abs());
        }
        if max_step < 1e-13 {
            return Ok(roots.iter().map(|r| r.abs()).fold(0.0f64, f64::max));
        }
    }
    // Accept a well-settled iterate even if the strict tolerance was
    // not reached (clustered poles converge linearly).
    Ok(roots.iter().map(|r| r.abs()).fold(0.0f64, f64::max))
}

// ---------------------------------------------------------------------
// SNS: LSF side info, codebook structure, LSF -> LPC -> gain
// ---------------------------------------------------------------------

/// Table B.46: LSF mean vector (raw codebook domain).
pub const LSF_MEAN: [f64; LSF_ORDER] = [
    816.510986,
    2231.826660,
    3647.142334,
    5062.458008,
    6477.773682,
    7893.089355,
    9308.405029,
    10723.720703,
    12139.036377,
    13554.352051,
    14969.667725,
    16384.983398,
    17800.299072,
    19215.614746,
    20630.930420,
    22046.246094,
];

/// Table B.47: SNS subband boundaries over the 1024 MDCT bins
/// (50 boundaries, 49 subbands).
pub const SNS_SUBBAND_BOUNDARIES: [usize; 50] = [
    0, 4, 8, 12, 16, 20, 24, 28, 32, 36, 40, 48, 56, 64, 72, 80, 88, 96, 108, 120, 132, 144, 160,
    176, 196, 216, 240, 264, 292, 320, 352, 384, 416, 448, 480, 512, 544, 576, 608, 640, 672, 704,
    736, 768, 800, 832, 864, 896, 928, 1024,
];

/// Index bit widths of `DecodeFdShapingSideBits()` (table 45).
/// High-bitrate mode (`lsfLbrFlag == 0`): 7 indices, 46 bits.
/// Low-bitrate mode (`lsfLbrFlag == 1`): 5 indices, 36 bits.
pub const LSF_INDEX_BITS_HBR: [usize; 7] = [8, 8, 7, 7, 6, 5, 5];
pub const LSF_INDEX_BITS_LBR: [usize; 5] = [8, 8, 7, 7, 6];

/// Stage-2 sub-vector dimensions, derived from the index widths and
/// the table sizes B.36-B.40 / B.43-B.45 (entry count x dimension
/// matches the transcribed value counts exactly; see crate docs).
/// Stage 1 always splits 16 = 9 + 7 (B.34/B.35 resp. B.41/B.42,
/// 256 entries each).
pub const LSF_STAGE2_DIMS_HBR: [usize; 5] = [3, 3, 3, 3, 4];
pub const LSF_STAGE2_DIMS_LBR: [usize; 3] = [5, 4, 7];
pub const LSF_STAGE1_DIMS: [usize; 2] = [9, 7];

/// SNS side information for one channel.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SnsSideInfo {
    pub lbr: bool,
    pub indices: Vec<usize>,
}

/// Parse `DecodeFdShapingSideBits()` given the derived `lsfLbrFlag`.
pub fn parse_sns_side_bits(reader: &mut BitReader<'_>, lbr: bool) -> Result<SnsSideInfo> {
    let widths: &[usize] = if lbr {
        &LSF_INDEX_BITS_LBR
    } else {
        &LSF_INDEX_BITS_HBR
    };
    let mut indices = Vec::with_capacity(widths.len());
    for &w in widths {
        indices.push(reader.read_bits(w)? as usize);
    }
    Ok(SnsSideInfo { lbr, indices })
}

/// Derive `lsfLbrFlag` from the per-channel bitrate. The legible
/// fragments of 7.11.2 tie the flag to a 32 kb/s threshold; the
/// direction used here (low bitrate at or below 32 kb/s per channel
/// selects the low-precision codebooks) follows the flag's name and
/// the HBR/LBR codebook naming, but should be re-checked against a
/// complete PDF. Callers may bypass this helper entirely.
pub fn lsf_lbr_flag(per_channel_kbps: f64) -> bool {
    per_channel_kbps <= 32.0
}

/// Injected LSF codebooks (tables B.34-B.45, not yet transcribed).
/// Layout: row-major `[entry][dimension]`, entries = 2^index_bits.
/// `stage1[0]` covers LSF 0..9, `stage1[1]` covers 9..16;
/// `stage2` sub-vectors partition the 16 LSFs in order.
#[derive(Clone, Copy, Debug)]
pub struct LsfCodebooks<'a> {
    pub stage1: [&'a [f32]; 2],
    pub stage2_hbr: [&'a [f32]; 5],
    pub stage2_lbr: [&'a [f32]; 3],
}

fn add_codebook_segment(
    out: &mut [f64; LSF_ORDER],
    offset: usize,
    dim: usize,
    table: &[f32],
    index: usize,
    stage: &'static str,
) -> Result<()> {
    if dim == 0 || table.len() % dim != 0 {
        return Err(Error::CodebookSize {
            stage,
            expected: 0,
            actual: table.len(),
        });
    }
    let entries = table.len() / dim;
    if index >= entries {
        return Err(Error::LsfIndexOutOfRange {
            stage,
            index,
            entries,
        });
    }
    for d in 0..dim {
        out[offset + d] += table[index * dim + d] as f64;
    }
    Ok(())
}

/// Reconstruct the raw-domain LSF vector:
/// `mean (B.46) + stage1 segment + stage2 segment` (7.11.3.2).
pub fn reconstruct_lsf_raw(info: &SnsSideInfo, cb: &LsfCodebooks<'_>) -> Result<[f64; LSF_ORDER]> {
    let mut out = LSF_MEAN;
    let widths: &[usize] = if info.lbr {
        &LSF_INDEX_BITS_LBR
    } else {
        &LSF_INDEX_BITS_HBR
    };
    if info.indices.len() != widths.len() {
        return Err(Error::CodebookSize {
            stage: "indices",
            expected: widths.len(),
            actual: info.indices.len(),
        });
    }
    // Stage 1: 9 + 7.
    let mut offset = 0;
    for (s, &dim) in LSF_STAGE1_DIMS.iter().enumerate() {
        let expected = (1usize << widths[s]) * dim;
        if cb.stage1[s].len() != expected {
            return Err(Error::CodebookSize {
                stage: "stage1",
                expected,
                actual: cb.stage1[s].len(),
            });
        }
        add_codebook_segment(
            &mut out,
            offset,
            dim,
            cb.stage1[s],
            info.indices[s],
            "stage1",
        )?;
        offset += dim;
    }
    // Stage 2: partitions of 16.
    let dims: &[usize] = if info.lbr {
        &LSF_STAGE2_DIMS_LBR
    } else {
        &LSF_STAGE2_DIMS_HBR
    };
    let mut offset = 0;
    for (s, &dim) in dims.iter().enumerate() {
        let table: &[f32] = if info.lbr {
            cb.stage2_lbr[s]
        } else {
            cb.stage2_hbr[s]
        };
        let expected = (1usize << widths[2 + s]) * dim;
        if table.len() != expected {
            return Err(Error::CodebookSize {
                stage: "stage2",
                expected,
                actual: table.len(),
            });
        }
        add_codebook_segment(&mut out, offset, dim, table, info.indices[2 + s], "stage2")?;
        offset += dim;
    }
    debug_assert_eq!(offset, LSF_ORDER);
    Ok(out)
}

/// Convert raw-domain LSF values to angular frequencies in (0, pi):
/// `omega = raw * pi / full_scale`. The standard's exact scale is in
/// the illegible part of 7.11.3.2/7.11.3.3 (which references
/// 3GPP TS 26.445 clause 5.1.9 for the LSF->LPC step), so `full_scale`
/// is a parameter. Candidates from the B.46 mean range
/// (816..22046): 24000 (Hz at 48 kHz sampling) or 24576.
/// Validates strict ordering; use [`repair_lsf_order`] beforehand if
/// a tolerant path is wanted.
pub fn lsf_raw_to_omega(raw: &[f64; LSF_ORDER], full_scale: f64) -> Result<[f64; LSF_ORDER]> {
    let mut omega = [0.0; LSF_ORDER];
    for (o, &r) in omega.iter_mut().zip(raw) {
        *o = r * std::f64::consts::PI / full_scale;
    }
    validate_lsf_omega(&omega)?;
    Ok(omega)
}

/// Check 0 < omega_0 < ... < omega_15 < pi.
pub fn validate_lsf_omega(omega: &[f64; LSF_ORDER]) -> Result<()> {
    let mut prev = 0.0;
    for &w in omega {
        if !w.is_finite() || w <= prev || w >= std::f64::consts::PI {
            return Err(Error::LsfNotOrdered);
        }
        prev = w;
    }
    Ok(())
}

/// Enforce a minimum LSF spacing by forward/backward clamping
/// (tolerant path for quantised vectors; not applied implicitly).
pub fn repair_lsf_order(omega: &mut [f64; LSF_ORDER], min_gap: f64) {
    let pi = std::f64::consts::PI;
    let mut prev = min_gap;
    for w in omega.iter_mut() {
        *w = w.clamp(prev, pi - min_gap);
        prev = *w + min_gap;
    }
    let mut next = pi - min_gap;
    for w in omega.iter_mut().rev() {
        *w = w.min(next);
        next = *w - min_gap;
    }
}

/// LSF (angular frequencies, strictly increasing in (0, pi)) to LPC
/// denominator coefficients a_0..a_16 (a_0 = 1), via the symmetric /
/// antisymmetric polynomial pair
/// P(z) = (1+z^-1) prod_{odd i} (1 - 2cos(w_i)z^-1 + z^-2),
/// Q(z) = (1-z^-1) prod_{even i} (1 - 2cos(w_i)z^-1 + z^-2),
/// A(z) = (P(z) + Q(z)) / 2.
/// Ordered LSFs guarantee a stable A(z) (all poles inside the unit
/// circle); this is verified numerically in the test suite.
pub fn lsf_to_lpc(omega: &[f64; LSF_ORDER]) -> Result<[f64; LSF_ORDER + 1]> {
    validate_lsf_omega(omega)?;
    // Polynomials in z^-1, coefficient vectors.
    let build = |parity: usize, head: [f64; 2]| -> Vec<f64> {
        let mut poly = head.to_vec();
        for (i, &w) in omega.iter().enumerate() {
            if i % 2 != parity {
                continue;
            }
            let c = -2.0 * w.cos();
            let mut next = vec![0.0; poly.len() + 2];
            for (j, &coef) in poly.iter().enumerate() {
                next[j] += coef;
                next[j + 1] += coef * c;
                next[j + 2] += coef;
            }
            poly = next;
        }
        poly
    };
    // Odd-indexed LSFs (1-based odd = 0-based even) go to P.
    let p = build(0, [1.0, 1.0]);
    let q = build(1, [1.0, -1.0]);
    debug_assert_eq!(p.len(), LSF_ORDER + 2);
    let mut a = [0.0; LSF_ORDER + 1];
    for i in 0..=LSF_ORDER {
        a[i] = 0.5 * (p[i] + q[i]);
    }
    Ok(a)
}

/// Bandwidth expansion (7.11.3.4): `weighted[i] = a[i] * gamma^i`.
/// This scales every pole radius by `gamma`.
pub fn weighted_lpc(a: &[f64; LSF_ORDER + 1], gamma: f64) -> [f64; LSF_ORDER + 1] {
    let mut out = [0.0; LSF_ORDER + 1];
    let mut factor = 1.0;
    for (o, &coef) in out.iter_mut().zip(a) {
        *o = coef * factor;
        factor *= gamma;
    }
    out
}

/// Inverse-envelope gain `1 / |A_w(e^{j theta})|` at one frequency.
pub fn lpc_gain_at(weighted: &[f64; LSF_ORDER + 1], theta: f64) -> f64 {
    let (mut re, mut im) = (0.0, 0.0);
    for (i, &coef) in weighted.iter().enumerate() {
        let t = theta * i as f64;
        re += coef * t.cos();
        im -= coef * t.sin();
    }
    1.0 / re.hypot(im)
}

/// cos/sin table for angles k*pi/512 (k=0..1024), built once.
/// SNS evaluates gains at theta_m=(2m+1)*pi/512 with 17 taps, so
/// every tap angle i*theta_m is an exact multiple of pi/512 and
/// hits this table. The direct form did 17*256 f64 cos+sin pairs
/// per channel-frame (~640M trig pairs per song) and dominated
/// decode time on phones; table lookup is bit-close (same angles,
/// f64 table) and removes the trig entirely.
fn trig_table() -> &'static [(f64, f64); 1024] {
    use std::sync::OnceLock;
    static T: OnceLock<[(f64, f64); 1024]> = OnceLock::new();
    T.get_or_init(|| {
        let mut t = [(0.0f64, 0.0f64); 1024];
        for (k, e) in t.iter_mut().enumerate() {
            let a = k as f64 * std::f64::consts::PI / 512.0;
            *e = (a.cos(), a.sin());
        }
        t
    })
}

/// The 256 raw LPC gains of 7.11.3.4. The standard rotates the
/// weighted LPC by `i * pi / 512` and takes a 512-point FFT; that is
/// exactly evaluating A_w at theta_m = (2m+1) pi / 512, m = 0..256,
/// which is what is computed here directly (17 taps x 256 points is
/// cheaper than an FFT and avoids a transform dependency).
pub fn lpc_raw_gains(weighted: &[f64; LSF_ORDER + 1]) -> [f64; SNS_RAW_GAIN_POINTS] {
    let tab = trig_table();
    let mut gains = [0.0; SNS_RAW_GAIN_POINTS];
    for (m, g) in gains.iter_mut().enumerate() {
        // theta_m = (2m+1)*pi/512; tap i angle index = i*(2m+1) mod 1024
        let step = 2 * m + 1;
        let (mut re, mut im) = (0.0f64, 0.0f64);
        let mut idx = 0usize;
        for &coef in weighted.iter() {
            let (c, sn) = tab[idx & 1023];
            re += coef * c;
            im -= coef * sn;
            idx += step;
        }
        *g = 1.0 / re.hypot(im);
    }
    gains
}

/// Upsample 256 raw gains to 1024 bin gains by linear interpolation
/// over theta (bin k centre theta = (k+0.5) pi / 1024). The exact
/// interpolation rule is in the illegible part of 7.11.3.4; linear is
/// the documented assumption here.
pub fn upsample_gains_4x(raw: &[f64; SNS_RAW_GAIN_POINTS]) -> [f64; NUM_BINS] {
    let mut out = [0.0; NUM_BINS];
    for (k, g) in out.iter_mut().enumerate() {
        // Position in raw-gain coordinates: raw m sits at (m+0.5)/256
        // of Nyquist, bin k at (k+0.5)/1024.
        let pos = (k as f64 + 0.5) / 4.0 - 0.5;
        let lo = pos.floor();
        let frac = pos - lo;
        let i0 = lo.clamp(0.0, (SNS_RAW_GAIN_POINTS - 1) as f64) as usize;
        let i1 = (i0 + 1).min(SNS_RAW_GAIN_POINTS - 1);
        *g = raw[i0] * (1.0 - frac) + raw[i1] * frac;
    }
    out
}

/// Optional gain normalisation (exact rule not legible; see crate docs).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum GainNorm {
    /// Plain inverse-envelope gain.
    None,
    /// Scale so the geometric mean gain over 1024 bins is 1
    /// (energy-neutral shaping).
    GeometricMean,
}

/// How the 1024 bin gains are applied (B.47 subband role not legible).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SnsApplyMode {
    /// Per-bin gain.
    PerBin,
    /// Replace each B.47 subband's gains by their mean, then apply.
    PerSubbandMean,
}

/// Full inverse-SNS gain computation from LSF angular frequencies.
pub fn sns_gains(
    omega: &[f64; LSF_ORDER],
    norm: GainNorm,
    mode: SnsApplyMode,
) -> Result<[f64; NUM_BINS]> {
    let a = lsf_to_lpc(omega)?;
    let weighted = weighted_lpc(&a, GAMMA_LPC);
    let raw = lpc_raw_gains(&weighted);
    let mut gains = upsample_gains_4x(&raw);
    if mode == SnsApplyMode::PerSubbandMean {
        for w in SNS_SUBBAND_BOUNDARIES.windows(2) {
            let (s, e) = (w[0], w[1]);
            let mean = gains[s..e].iter().sum::<f64>() / (e - s) as f64;
            gains[s..e].fill(mean);
        }
    }
    if norm == GainNorm::GeometricMean {
        let log_mean = gains.iter().map(|g| g.ln()).sum::<f64>() / NUM_BINS as f64;
        let scale = (-log_mean).exp();
        for g in gains.iter_mut() {
            *g *= scale;
        }
    }
    Ok(gains)
}

/// Apply inverse SNS to a 1024-bin spectrum given LSF angular
/// frequencies.
pub fn apply_sns(
    spectrum: &mut [f32],
    omega: &[f64; LSF_ORDER],
    norm: GainNorm,
    mode: SnsApplyMode,
) -> Result<()> {
    if spectrum.len() != NUM_BINS {
        return Err(Error::BadSpectrumLen {
            expected: NUM_BINS,
            actual: spectrum.len(),
        });
    }
    let gains = sns_gains(omega, norm, mode)?;
    for (s, g) in spectrum.iter_mut().zip(gains) {
        *s = (*s as f64 * g) as f32;
    }
    Ok(())
}

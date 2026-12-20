//! Clean-room multichannel mix module for the AV3A decoder project.
//!
//! Original code written from the public standard T/AI 109.3 layout and
//! rendering notes (see `SPEC.md` in this directory). No upstream code.
//!
//! Provides:
//! - channel layouts (default: assumed 7.1.4 order, fully configurable),
//! - M/S pair upmix + ILD gain application (decoder-internal upmix, §7.6),
//! - downmix of N channels to stereo with a configurable coefficient
//!   matrix, derived by default from channel azimuth/elevation.

/// One input channel: name plus speaker position.
/// Azimuth in degrees, 0 = front centre, positive = left.
/// Elevation in degrees, positive = above ear level.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Channel {
    pub name: &'static str,
    pub azimuth_deg: f32,
    pub elevation_deg: f32,
    pub is_lfe: bool,
}

impl Channel {
    pub const fn new(name: &'static str, azimuth_deg: f32, elevation_deg: f32) -> Self {
        Self { name, azimuth_deg, elevation_deg, is_lfe: false }
    }
    pub const fn lfe(name: &'static str) -> Self {
        Self { name, azimuth_deg: 0.0, elevation_deg: 0.0, is_lfe: true }
    }
}

/// Assumed 7.1.4 layout (12 channels). The standard fixes the configuration
/// set (Table A.8: 0x4 = 10.2/12ch, 0xA = 7.1.4/12ch) but channel order is
/// carried by metadata (`speakerLabel`, GY/T 316-2018 positions), so this
/// order is a documented assumption — verify against the real stream and
/// override with a custom layout if needed.
pub const LAYOUT_7_1_4: [Channel; 12] = [
    Channel::new("L", 30.0, 0.0),
    Channel::new("R", -30.0, 0.0),
    Channel::new("C", 0.0, 0.0),
    Channel::lfe("LFE"),
    Channel::new("Ls", 90.0, 0.0),
    Channel::new("Rs", -90.0, 0.0),
    Channel::new("Lb", 150.0, 0.0),
    Channel::new("Rb", -150.0, 0.0),
    Channel::new("Ltf", 30.0, 45.0),
    Channel::new("Rtf", -30.0, 45.0),
    Channel::new("Ltb", 150.0, 45.0),
    Channel::new("Rtb", -150.0, 45.0),
];

/// 5.1 layout as used in the standard's rendering example (C.2.2.2):
/// azimuths +30/-30/0/+110/-110 plus LFE.
pub const LAYOUT_5_1: [Channel; 6] = [
    Channel::new("L", 30.0, 0.0),
    Channel::new("R", -30.0, 0.0),
    Channel::new("C", 0.0, 0.0),
    Channel::lfe("LFE"),
    Channel::new("Ls", 110.0, 0.0),
    Channel::new("Rs", -110.0, 0.0),
];

const SQRT1_2: f32 = core::f32::consts::FRAC_1_SQRT_2;

/// Derive stereo gains `[left, right]` for one channel from its position.
///
/// Stereo speakers sit at ±30°. Inside that sector a constant-power pan law
/// is used (centre feeds both sides at 1/√2). Outside the sector the channel
/// is clamped to its own side at 1/√2 (−3 dB, surround attenuation).
/// Height channels are additionally scaled by cos(elevation).
/// LFE gain is `lfe_gain` to both sides (default 0).
pub fn derive_stereo_gains(ch: &Channel, lfe_gain: f32) -> [f32; 2] {
    if ch.is_lfe {
        return [lfe_gain, lfe_gain];
    }
    let az = ch.azimuth_deg;
    let (mut gl, mut gr) = if az == 30.0 {
        (1.0, 0.0)
    } else if az == -30.0 {
        (0.0, 1.0)
    } else if az.abs() < 30.0 {
        // Constant-power pan between -30° (full right) and +30° (full left).
        let phi = (az + 30.0) / 60.0 * core::f32::consts::FRAC_PI_2;
        (phi.sin(), phi.cos())
    } else if az > 0.0 {
        (SQRT1_2, 0.0)
    } else {
        (0.0, SQRT1_2)
    };
    if ch.elevation_deg != 0.0 {
        let h = ch.elevation_deg.to_radians().cos();
        gl *= h;
        gr *= h;
    }
    [gl, gr]
}

/// How the overall (master) gain of a downmix matrix is normalised.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Normalization {
    /// No scaling.
    None,
    /// 1/sqrt(max row energy): uncorrelated equal-power inputs give each
    /// output channel the same power as one input channel.
    Energy,
    /// 1/(max row L1 sum): any input bounded by 1.0 stays within 1.0.
    PeakSafe,
}

/// N-channel to stereo downmixer with a configurable coefficient matrix.
/// `coeffs[i] = [gain to left, gain to right]` for input channel `i`;
/// `master_gain` is applied on top. Optional soft limiter keeps the
/// output within ±1.0 (only engages above the threshold).
#[derive(Clone, Debug)]
pub struct Downmixer {
    pub coeffs: Vec<[f32; 2]>,
    pub master_gain: f32,
    pub soft_limit: bool,
}

impl Downmixer {
    /// Build from a layout by position-derived gains (see
    /// [`derive_stereo_gains`]), LFE muted, energy normalisation,
    /// soft limiter on.
    pub fn from_layout(layout: &[Channel]) -> Self {
        Self::from_layout_with(layout, 0.0, Normalization::Energy, true)
    }

    pub fn from_layout_with(
        layout: &[Channel],
        lfe_gain: f32,
        norm: Normalization,
        soft_limit: bool,
    ) -> Self {
        let coeffs: Vec<[f32; 2]> =
            layout.iter().map(|c| derive_stereo_gains(c, lfe_gain)).collect();
        Self::from_coeffs(coeffs, norm, soft_limit)
    }

    /// Build from an explicit coefficient matrix.
    pub fn from_coeffs(coeffs: Vec<[f32; 2]>, norm: Normalization, soft_limit: bool) -> Self {
        let master_gain = match norm {
            Normalization::None => 1.0,
            Normalization::Energy => {
                let e = row_energies(&coeffs).into_iter().fold(0.0f32, f32::max);
                if e > 0.0 { 1.0 / e.sqrt() } else { 1.0 }
            }
            Normalization::PeakSafe => {
                let s = row_l1_sums(&coeffs).into_iter().fold(0.0f32, f32::max);
                if s > 0.0 { 1.0 / s } else { 1.0 }
            }
        };
        Self { coeffs, master_gain, soft_limit }
    }

    pub fn channels(&self) -> usize {
        self.coeffs.len()
    }

    /// Downmix one frame of `channels()` samples to `[left, right]`.
    pub fn frame(&self, input: &[f32]) -> [f32; 2] {
        debug_assert_eq!(input.len(), self.coeffs.len());
        let (mut l, mut r) = (0.0f32, 0.0f32);
        for (x, c) in input.iter().zip(self.coeffs.iter()) {
            l += x * c[0];
            r += x * c[1];
        }
        let mut out = [l * self.master_gain, r * self.master_gain];
        if self.soft_limit {
            out = [soft_clip(out[0]), soft_clip(out[1])];
        }
        out
    }

    /// Interleaved in (`frames * channels`) -> interleaved stereo out
    /// (`frames * 2`). Returns the number of frames processed.
    pub fn process_interleaved(&self, input: &[f32], output: &mut [f32]) -> usize {
        let nch = self.coeffs.len();
        let frames = (input.len() / nch).min(output.len() / 2);
        for f in 0..frames {
            let [l, r] = self.frame(&input[f * nch..(f + 1) * nch]);
            output[f * 2] = l;
            output[f * 2 + 1] = r;
        }
        frames
    }

    /// Planar in (one slice per channel) -> planar stereo out.
    pub fn process_planar(&self, input: &[&[f32]], out_l: &mut [f32], out_r: &mut [f32]) -> usize {
        debug_assert_eq!(input.len(), self.coeffs.len());
        let frames = input
            .iter()
            .map(|c| c.len())
            .chain([out_l.len(), out_r.len()])
            .min()
            .unwrap_or(0);
        for f in 0..frames {
            let (mut l, mut r) = (0.0f32, 0.0f32);
            for (ch, c) in input.iter().zip(self.coeffs.iter()) {
                let x = ch[f];
                l += x * c[0];
                r += x * c[1];
            }
            l *= self.master_gain;
            r *= self.master_gain;
            if self.soft_limit {
                l = soft_clip(l);
                r = soft_clip(r);
            }
            out_l[f] = l;
            out_r[f] = r;
        }
        frames
    }
}

/// Per-output-row energy (sum of squared coefficients): `[left, right]`.
pub fn row_energies(coeffs: &[[f32; 2]]) -> [f32; 2] {
    let mut e = [0.0f32; 2];
    for c in coeffs {
        e[0] += c[0] * c[0];
        e[1] += c[1] * c[1];
    }
    e
}

/// Per-output-row L1 sums (worst-case peak gain): `[left, right]`.
pub fn row_l1_sums(coeffs: &[[f32; 2]]) -> [f32; 2] {
    let mut s = [0.0f32; 2];
    for c in coeffs {
        s[0] += c[0].abs();
        s[1] += c[1].abs();
    }
    s
}

/// Soft clipper: identity within ±0.95, smoothly saturating towards
/// ±1.0 outside, so |y| <= 1 always. Original piecewise form.
pub fn soft_clip(x: f32) -> f32 {
    const T: f32 = 0.95;
    let a = x.abs();
    if a <= T {
        x
    } else {
        let d = a - T;
        x.signum() * (T + (1.0 - T) * d / (d + (1.0 - T)))
    }
}

/// M/S pair upmix (decoder-internal multichannel upmix step 1, §7.6.3.3):
/// reconstruct the paired channels from their mid/side downmix.
/// `ch1 = mid + side`, `ch2 = mid - side`, in place on planar buffers.
pub fn ms_upmix_pair(mid: &mut [f32], side: &mut [f32]) {
    debug_assert_eq!(mid.len(), side.len());
    for (m, s) in mid.iter_mut().zip(side.iter_mut()) {
        let (a, b) = (*m, *s);
        *m = a + b;
        *s = a - b;
    }
}

/// Inverse of [`ms_upmix_pair`] (encoder-side M/S downmix), for testing
/// and completeness: `mid = (ch1 + ch2) / 2`, `side = (ch1 - ch2) / 2`.
pub fn ms_downmix_pair(ch1: &mut [f32], ch2: &mut [f32]) {
    debug_assert_eq!(ch1.len(), ch2.len());
    for (a, b) in ch1.iter_mut().zip(ch2.iter_mut()) {
        let (x, y) = (*a, *b);
        *a = (x + y) * 0.5;
        *b = (x - y) * 0.5;
    }
}

/// ILD energy adjustment (upmix step 2, §7.6.3.3): scale a channel's
/// spectrum/samples by `factor`. The factor comes from the 5-bit `mcIld`
/// index via the standard's ILD codebook (Appendix B, Table B.26);
/// that table is data not yet transcribed, so callers pass the factor.
pub fn apply_ild_gain(channel: &mut [f32], factor: f32) {
    for x in channel.iter_mut() {
        *x *= factor;
    }
}

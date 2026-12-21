//! Clean-room inverse MDCT + window + overlap-add (OLA) for the av3a decoder.
//!
//! Everything here is an original implementation from the mathematical
//! definition of the MDCT; no upstream decoder code was consulted or copied.
//! Only the *parameters* come from the public standard T/AI 109.3
//! (see README.md in this directory for the evidence trail):
//!
//! * frame hop / output per frame: 1024 samples per channel
//! * long window: 2048-point inverse transform, 1024 coefficients, sine window
//! * short window: 8 blocks of 256-point inverse transform, 128 coefficients
//!   each (8 * 128 = 1024 coefficients per frame), sine window
//! * window-type control codes: 0x0 long, 0x1 short, 0x2 start (long->short,
//!   "切入"), 0x3 stop (short->long, "切出"); start/stop are asymmetric
//!   sine windows built from a long half, a flat section, a short half and a
//!   zero section (segment lengths 1024/448/128/448).
//!
//! Transform convention used by this module (internally consistent, and the
//! one the perfect-reconstruction tests verify):
//!
//! Forward (analysis, provided for tests / encoder-side use), block length
//! `2M`, `M` coefficients, window `w`:
//!   X[k] = sum_n w[n] x[n] cos( (pi/M) (n + 1/2 + M/2) (k + 1/2) )
//!
//! Inverse (synthesis):
//!   y[n] = w[n] * (2/M) sum_k X[k] cos( (pi/M) (n + 1/2 + M/2) (k + 1/2) )
//!
//! followed by 50% overlap-add. With a sine window (which satisfies the
//! Princen-Bradley condition w[n]^2 + w[n+M]^2 = 1) this reconstructs the
//! input exactly (up to floating-point round-off) for the legal window
//! sequences long->long, long->start->short->...->stop->long, short->short.
//!
//! NOTE / open alignment item: in the local copy of T/AI 109.3 the MDCT
//! formula itself is rendered as a non-textual equation, so the standard's
//! exact sign/phase/scale convention could not be read off the PDF text
//! layer. Frame lengths, window types and segment structure above *were*
//! read from the standard text. If a test vector later shows the standard
//! uses e.g. the opposite sign, that is a one-line change in `imdct`.

/// Samples produced per channel per frame (the hop size).
pub const FRAME_SAMPLES: usize = 1024;
/// Coefficients in a long (or start/stop) frame.
pub const LONG_COEFFS: usize = 1024;
/// Coefficients in one short block.
pub const SHORT_COEFFS: usize = 128;
/// Short blocks per short frame.
pub const SHORT_BLOCKS: usize = 8;
/// Offset of the first short block inside the 2048-sample synthesis buffer.
/// Derived from the start/stop segment layout: the short slope must line up
/// with the short slope of the neighbouring start/stop window, which sits
/// 448 samples into the overlap region: (1024 - 128) / 2 = 448.
pub const SHORT_OFFSET: usize = (FRAME_SAMPLES - SHORT_COEFFS) / 2;

/// Window type, values match the standard's window-type control parameter.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WindowKind {
    Long = 0x0,
    Short = 0x1,
    /// Long -> short transition ("切入窗" in the standard).
    Start = 0x2,
    /// Short -> long transition ("切出窗" in the standard).
    Stop = 0x3,
}

impl WindowKind {
    pub fn from_code(code: u8) -> Option<Self> {
        match code {
            0x0 => Some(WindowKind::Long),
            0x1 => Some(WindowKind::Short),
            0x2 => Some(WindowKind::Start),
            0x3 => Some(WindowKind::Stop),
            _ => None,
        }
    }
}

/// Sine window of length `2m`: w[n] = sin(pi (n + 1/2) / (2m)).
pub fn sine_window(m: usize) -> Vec<f32> {
    let n2 = 2 * m;
    (0..n2)
        .map(|n| (std::f32::consts::PI * (n as f32 + 0.5) / n2 as f32).sin())
        .collect()
}

/// The 2048-sample synthesis window for long / start / stop frames.
///
/// Segment layout (lengths sum to 2048):
/// * Long:  sine(2048)
/// * Start: left half of sine(2048) [1024], flat 1 [448],
///          right half of sine(256) [128], flat 0 [448]
/// * Stop:  flat 0 [448], left half of sine(256) [128],
///          flat 1 [448], right half of sine(2048) [1024]
///
/// For `WindowKind::Short` this returns the 256-sample short sine window;
/// short frames are handled block-wise in [`OlaDecoder`].
pub fn window(kind: WindowKind) -> Vec<f32> {
    match kind {
        WindowKind::Long => sine_window(LONG_COEFFS),
        WindowKind::Short => sine_window(SHORT_COEFFS),
        WindowKind::Start | WindowKind::Stop => {
            let long = sine_window(LONG_COEFFS);
            let short = sine_window(SHORT_COEFFS);
            let flat = SHORT_OFFSET; // 448
            let mut w = vec![0.0f32; 2 * FRAME_SAMPLES];
            if kind == WindowKind::Start {
                w[..FRAME_SAMPLES].copy_from_slice(&long[..FRAME_SAMPLES]);
                for v in &mut w[FRAME_SAMPLES..FRAME_SAMPLES + flat] {
                    *v = 1.0;
                }
                let s0 = FRAME_SAMPLES + flat;
                w[s0..s0 + SHORT_COEFFS].copy_from_slice(&short[SHORT_COEFFS..]);
                // remaining 448 samples stay 0
            } else {
                // first 448 samples stay 0
                w[flat..flat + SHORT_COEFFS].copy_from_slice(&short[..SHORT_COEFFS]);
                for v in &mut w[flat + SHORT_COEFFS..FRAME_SAMPLES] {
                    *v = 1.0;
                }
                w[FRAME_SAMPLES..].copy_from_slice(&long[FRAME_SAMPLES..]);
            }
            w
        }
    }
}

// ---------------------------------------------------------------------------
// Minimal complex arithmetic + iterative radix-2 FFT (original code).
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, Default)]
struct Cpx {
    re: f32,
    im: f32,
}

impl Cpx {
    fn new(re: f32, im: f32) -> Self {
        Cpx { re, im }
    }
    fn mul(self, o: Cpx) -> Cpx {
        Cpx::new(
            self.re * o.re - self.im * o.im,
            self.re * o.im + self.im * o.re,
        )
    }
    fn add(self, o: Cpx) -> Cpx {
        Cpx::new(self.re + o.re, self.im + o.im)
    }
    fn sub(self, o: Cpx) -> Cpx {
        Cpx::new(self.re - o.re, self.im - o.im)
    }
}

/// Precomputed FFT plan: bit-reversal order + twiddle table, so the hot
/// path does no trig and no allocation. `inverse = false`:
/// X[k] = sum_n x[n] exp(-2 pi i n k / N); `inverse = true` flips the sign
/// and applies no 1/N scaling (callers fold scaling into their own factor).
struct FftPlan {
    rev: Vec<usize>,
    /// Twiddles concatenated per stage: stage `len` contributes len/2
    /// entries exp(sign * 2 pi i k / len), k = 0..len/2.
    tw: Vec<Cpx>,
    tw_off: Vec<usize>, // offset of each stage (len = 2,4,8,...) in `tw`
}

impl FftPlan {
    fn new(n: usize, inverse: bool) -> Self {
        debug_assert!(n.is_power_of_two());
        let bits = n.trailing_zeros();
        let rev = (0..n)
            .map(|i| (i as u32).reverse_bits() as usize >> (32 - bits))
            .collect();
        let sign = if inverse { 1.0 } else { -1.0 };
        let mut tw = Vec::new();
        let mut tw_off = Vec::new();
        let mut len = 2;
        while len <= n {
            tw_off.push(tw.len());
            for k in 0..len / 2 {
                let ang = sign * 2.0 * std::f32::consts::PI * k as f32 / len as f32;
                tw.push(Cpx::new(ang.cos(), ang.sin()));
            }
            len <<= 1;
        }
        FftPlan { rev, tw, tw_off }
    }

    fn run(&self, a: &mut [Cpx]) {
        let n = a.len();
        for i in 0..n {
            let j = self.rev[i];
            if i < j {
                a.swap(i, j);
            }
        }
        let mut len = 2;
        let mut stage = 0;
        while len <= n {
            let tw = &self.tw[self.tw_off[stage]..self.tw_off[stage] + len / 2];
            for chunk in a.chunks_exact_mut(len) {
                for k in 0..len / 2 {
                    let u = chunk[k];
                    let v = chunk[k + len / 2].mul(tw[k]);
                    chunk[k] = u.add(v);
                    chunk[k + len / 2] = u.sub(v);
                }
            }
            len <<= 1;
            stage += 1;
        }
    }
}

/// Precomputed MDCT/IMDCT plan for one size M: FFT plan + rotation tables.
struct TransformPlan {
    m: usize,
    fft: FftPlan,
    pre: Vec<Cpx>,
    post: Vec<Cpx>,
    scratch: Vec<Cpx>,
}

impl TransformPlan {
    /// Inverse transform plan (see module docs for the derivation).
    fn imdct(m: usize) -> Self {
        let a = 0.5 + m as f32 / 2.0;
        let pre = (0..m)
            .map(|k| {
                let ph = std::f32::consts::PI * a * k as f32 / m as f32;
                Cpx::new(ph.cos(), ph.sin())
            })
            .collect();
        let post = (0..2 * m)
            .map(|n| {
                let ph = std::f32::consts::PI * (n as f32 + a) / (2.0 * m as f32);
                Cpx::new(ph.cos(), ph.sin())
            })
            .collect();
        TransformPlan {
            m,
            fft: FftPlan::new(2 * m, true),
            pre,
            post,
            scratch: vec![Cpx::default(); 2 * m],
        }
    }

    /// Forward transform plan. Derivation: with a = 1/2 + M/2,
    /// X[k] = Re{ exp(i pi a (k+1/2)/M) *
    ///            sum_n u[n] exp(i pi n (k+1/2)/M) }, and the inner sum is a
    /// length-2M DFT with positive exponent of u[n] exp(i pi n/(2M)).
    fn mdct(m: usize) -> Self {
        let a = 0.5 + m as f32 / 2.0;
        let pre = (0..2 * m)
            .map(|n| {
                let ph = std::f32::consts::PI * n as f32 / (2.0 * m as f32);
                Cpx::new(ph.cos(), ph.sin())
            })
            .collect();
        let post = (0..m)
            .map(|k| {
                let ph = std::f32::consts::PI * a * (k as f32 + 0.5) / m as f32;
                Cpx::new(ph.cos(), ph.sin())
            })
            .collect();
        TransformPlan {
            m,
            fft: FftPlan::new(2 * m, true),
            pre,
            post,
            scratch: vec![Cpx::default(); 2 * m],
        }
    }

    fn run_imdct(&mut self, coeffs: &[f32], out: &mut [f32]) {
        debug_assert_eq!(coeffs.len(), self.m);
        debug_assert_eq!(out.len(), 2 * self.m);
        for v in self.scratch.iter_mut() {
            *v = Cpx::default();
        }
        for (k, &x) in coeffs.iter().enumerate() {
            self.scratch[k] = Cpx::new(x * self.pre[k].re, x * self.pre[k].im);
        }
        // Disjoint borrows: run FFT on a taken scratch buffer.
        let mut buf = std::mem::take(&mut self.scratch);
        self.fft.run(&mut buf);
        let scale = 2.0 / self.m as f32;
        for (n, slot) in out.iter_mut().enumerate() {
            // Re{ post[n] * buf[n] }
            *slot = scale * (self.post[n].re * buf[n].re - self.post[n].im * buf[n].im);
        }
        self.scratch = buf;
    }

    fn run_mdct(&mut self, block: &[f32], out: &mut [f32]) {
        debug_assert_eq!(block.len(), 2 * self.m);
        debug_assert_eq!(out.len(), self.m);
        for (n, &x) in block.iter().enumerate() {
            self.scratch[n] = Cpx::new(x * self.pre[n].re, x * self.pre[n].im);
        }
        let mut buf = std::mem::take(&mut self.scratch);
        self.fft.run(&mut buf);
        for (k, slot) in out.iter_mut().enumerate() {
            *slot = self.post[k].re * buf[k].re - self.post[k].im * buf[k].im;
        }
        self.scratch = buf;
    }
}

/// Inverse MDCT: `coeffs.len()` = M (power of two), writes `2M` samples to
/// `out` (unwindowed; apply [`window`] and overlap-add afterwards, or use
/// [`OlaDecoder`], which caches plans and is the fast path).
pub fn imdct(coeffs: &[f32], out: &mut [f32]) {
    let m = coeffs.len();
    assert!(m.is_power_of_two() && m >= 2, "M must be a power of two >= 2");
    assert_eq!(out.len(), 2 * m, "out must hold 2M samples");
    TransformPlan::imdct(m).run_imdct(coeffs, out);
}

/// Forward MDCT (analysis), mainly for tests: `block` holds `2M` already
/// windowed samples, writes `M` coefficients.
pub fn mdct(block: &[f32], out: &mut [f32]) {
    let m = out.len();
    assert!(m.is_power_of_two() && m >= 2, "M must be a power of two >= 2");
    assert_eq!(block.len(), 2 * m, "block must hold 2M samples");
    TransformPlan::mdct(m).run_mdct(block, out);
}

/// f32 convenience wrapper around [`imdct`] (core math stays f32; the
/// decoder pipeline can hand over f32 coefficients directly).
pub fn imdct_f32(coeffs: &[f32], out: &mut [f32]) {
    let c: Vec<f32> = coeffs.iter().map(|&v| v as f32).collect();
    let mut tmp = vec![0.0f32; out.len()];
    imdct(&c, &mut tmp);
    for (o, v) in out.iter_mut().zip(tmp) {
        *o = v as f32;
    }
}

// ---------------------------------------------------------------------------
// Streaming overlap-add decoder for one channel.
// ---------------------------------------------------------------------------

/// Per-channel IMDCT + window + OLA state: just the 1024-sample tail of the
/// previous synthesis buffer.
pub struct OlaDecoder {
    tail: [f32; FRAME_SAMPLES],
    long_plan: TransformPlan,
    short_plan: TransformPlan,
    long_win: Vec<f32>,
    start_win: Vec<f32>,
    stop_win: Vec<f32>,
    short_win: Vec<f32>,
}

impl Default for OlaDecoder {
    fn default() -> Self {
        Self::new()
    }
}

impl OlaDecoder {
    pub fn new() -> Self {
        OlaDecoder {
            tail: [0.0; FRAME_SAMPLES],
            long_plan: TransformPlan::imdct(LONG_COEFFS),
            short_plan: TransformPlan::imdct(SHORT_COEFFS),
            long_win: window(WindowKind::Long),
            start_win: window(WindowKind::Start),
            stop_win: window(WindowKind::Stop),
            short_win: window(WindowKind::Short),
        }
    }

    pub fn reset(&mut self) {
        self.tail = [0.0; FRAME_SAMPLES];
    }

    /// Decode one frame: `coeffs` must hold exactly 1024 coefficients.
    /// For short frames the layout is 8 consecutive blocks of 128
    /// coefficients in time order (i.e. after spectrum de-grouping /
    /// de-interleaving). Writes 1024 PCM samples to `out`.
    pub fn process_frame(&mut self, kind: WindowKind, coeffs: &[f32], out: &mut [f32]) {
        assert_eq!(coeffs.len(), FRAME_SAMPLES, "one frame = 1024 coefficients");
        assert_eq!(out.len(), FRAME_SAMPLES, "one frame = 1024 output samples");
        // Synthesis buffer: previous tail in the first half, new windowed
        // block(s) added on top; emit first half, keep second as new tail.
        let mut buf = [0.0f32; 2 * FRAME_SAMPLES];
        buf[..FRAME_SAMPLES].copy_from_slice(&self.tail);
        match kind {
            WindowKind::Long | WindowKind::Start | WindowKind::Stop => {
                let w = match kind {
                    WindowKind::Long => &self.long_win,
                    WindowKind::Start => &self.start_win,
                    _ => &self.stop_win,
                };
                let mut y = [0.0f32; 2 * FRAME_SAMPLES];
                self.long_plan.run_imdct(coeffs, &mut y);
                for i in 0..2 * FRAME_SAMPLES {
                    buf[i] += y[i] * w[i];
                }
            }
            WindowKind::Short => {
                let mut y = [0.0f32; 2 * SHORT_COEFFS];
                for b in 0..SHORT_BLOCKS {
                    self.short_plan.run_imdct(
                        &coeffs[b * SHORT_COEFFS..(b + 1) * SHORT_COEFFS],
                        &mut y,
                    );
                    let off = SHORT_OFFSET + b * SHORT_COEFFS;
                    for i in 0..2 * SHORT_COEFFS {
                        buf[off + i] += y[i] * self.short_win[i];
                    }
                }
            }
        }
        out.copy_from_slice(&buf[..FRAME_SAMPLES]);
        self.tail.copy_from_slice(&buf[FRAME_SAMPLES..]);
    }
}

//! Benchmark: per-frame IMDCT+OLA cost and extrapolation to a full song.
//! Reference file from the clean-room README: 12244 frames, 12 channels,
//! 44100 Hz, 284.305 s. Run: cargo run --release

use av3a_imdct::*;
use std::hint::black_box;
use std::time::Instant;

fn rng(seed: &mut u64) -> f64 {
    *seed = seed
        .wrapping_mul(6364136223846793005)
        .wrapping_add(1442695040888963407);
    ((*seed >> 33) as u32) as f64 / 2147483648.0 - 1.0
}

fn bench(kind: WindowKind, iters: usize) -> f64 {
    // seconds per channel-frame
    let mut seed = 0xfeed_face_cafe_f00du64;
    let coeffs: Vec<f32> = (0..FRAME_SAMPLES).map(|_| rng(&mut seed) as f32).collect();
    let mut dec = OlaDecoder::new();
    let mut out = [0.0f32; FRAME_SAMPLES];
    // warm-up
    for _ in 0..200 {
        dec.process_frame(kind, black_box(&coeffs), &mut out);
    }
    // Best of 5 rounds: the sandbox CPU is shared/throttled, so the minimum
    // is the least-contended estimate of the module's own cost.
    let mut best = f64::INFINITY;
    for _ in 0..5 {
        let t0 = Instant::now();
        for _ in 0..iters {
            dec.process_frame(kind, black_box(&coeffs), &mut out);
            black_box(&out);
        }
        best = best.min(t0.elapsed().as_secs_f64() / iters as f64);
    }
    best
}

fn main() {
    let frames = 12_244usize;
    let channels = 12usize;
    let duration_s = 284.305f64;

    for (name, kind) in [
        ("long  (2048-pt)", WindowKind::Long),
        ("start (2048-pt)", WindowKind::Start),
        ("short (8x256-pt)", WindowKind::Short),
    ] {
        let per = bench(kind, 20_000);
        let total = per * frames as f64 * channels as f64;
        println!(
            "{name}: {:.2} us/channel-frame | 12ch x {frames} frames = {:.3} s \
             for {duration_s:.1} s audio ({:.0}x realtime, IMDCT+OLA only)",
            per * 1e6,
            total,
            duration_s / total
        );
    }
}

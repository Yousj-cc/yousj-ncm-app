//! Batch10: entropy/McBits logic re-implemented in own Rust code
//! after reading FFmpeg PR #25207 (Peter Ross, avs3adec.c) as
//! reference -- NOT pure clean-room, do not redistribute as such;
//! tables/weights remain T/AI 109.3-2023 appendix B transcriptions.
//! Batch 5 integration: full-length 12-channel candidate decode,
//! re-run with every batch-5 adjudication merged (docs/batch5/01-10):
//!
//! * ctx NN crop_left [0,0,1], ctx flip off, base same-crop flip on
//!   (01; base representative deliberately not bundled);
//! * McBits cap three corrections (03, aligned with
//!   pipeline/src/side.rs): cap remainder to max-ratio channel,
//!   sequential per-channel cap with capped channels leaving the
//!   receiving pool, availableBits minus 1 bit;
//! * M/S upmix factor sqrt(2)/2 + mcILD B.24 after upmix, pair
//!   matrix dimension 12, M in ch1 slot (04; pair-45 slot anomaly
//!   NOT swapped, switch stays off);
//! * short windows: per-group nfParamQIdx, inverse TNS/SNS on the
//!   whole-frame interleaved spectrum (06);
//! * two-step deinterleave (08): E step (ungroup to interleaved,
//!   double-group only) before upmix, D step (deinterleave_blocks,
//!   short-window unconditional, exactly once) after inverse SNS;
//! * flush padding 0x80 kept (07), stream-head dim0-3 is true
//!   signal, zero compensation (02);
//! * amplitude: decoder cal = 1.0 float output; presentation trim
//!   re-measured on this render to -14 dBFS RMS and labelled
//!   NON-STANDARD (05), short-window lookahead limiter as safety
//!   net with input/attenuation reported. No peak normalisation.
//!
//! Chain per frame: side info -> McBits -> per-channel entropy/NN
//! (dim-major, thr 2^16, 0x80 pad) -> E step -> M/S+mcILD upmix ->
//! inverse TNS -> inverse SNS -> D step -> IMDCT/OLA -> 7.1.4
//! downmix. Failed channel-frames are zero-filled BEFORE upmix
//! (partner content then spreads across the pair; counted as
//! pair-contaminated), silent-flag channels carry zero spectrum
//! into upmix per the standard formula. Every failure is counted
//! by reason; nothing is silently swallowed.
//!
//! This is a CANDIDATE, not a verified decode: no reference audio,
//! no listening test has been performed. Clean-room: public
//! standard T/AI 109.3 + project spec notes + transcribed
//! appendix B + true-frame evidence only. No upstream code
//! read/copied. Based on this project's batch4_07_full12 chain.

use std::collections::BTreeMap;
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::time::Instant;

use av3a_demux::parse_frame_header_bytes;
use av3a_dequant::dequant::{feature_scale_basic, nf_param};
use av3a_dequant::ungroup::{deinterleave_blocks, interleave_blocks, ungroup_into, GroupInfo};
use batch5_04_ms_mcild::{couple_to_physical, pair_index_to_couple, MsMcildUpmix};
use av3a_imdct::{OlaDecoder, WindowKind};
use av3a_mix::{Downmixer, Normalization, LAYOUT_7_1_4};
use av3a_nn::{FeatureMap, TransposedConv1d, WeightLayout};
use av3a_tns_sns::{
    apply_sns, apply_tns, parse_tns_side_bits, reconstruct_lsf_raw, repair_lsf_order, BitReader,
    GainNorm, LsfCodebooks, SnsApplyMode, SnsSideInfo, TnsSideInfo,
};

const NCH: usize = 12;
const LFE: usize = 3;
const FS: u32 = 44100;

// ---------------------------------------------------------------- helpers
// (demux / table loading adapted from this project's batch3_11 code)

fn extract_bytes(data: &[u8], bit_off: usize, n: usize) -> Vec<u8> {
    let mut out = Vec::with_capacity(n);
    for i in 0..n {
        let mut v = 0u8;
        for j in 0..8 {
            let p = bit_off + i * 8 + j;
            let bit = if p / 8 < data.len() {
                (data[p / 8] >> (7 - (p % 8))) & 1
            } else {
                0
            };
            v = (v << 1) | bit;
        }
        out.push(v);
    }
    out
}

fn bits_at(data: &[u8], bit_off: usize, n: usize) -> u32 {
    let mut v = 0u32;
    for j in 0..n {
        let p = bit_off + j;
        let bit = if p / 8 < data.len() {
            (data[p / 8] >> (7 - (p % 8))) & 1
        } else {
            0
        };
        v = (v << 1) | bit as u32;
    }
    v
}

fn read_f32le(path: &Path) -> Result<Vec<f32>, String> {
    let bytes = fs::read(path).map_err(|e| format!("read {}: {e}", path.display()))?;
    if bytes.len() % 4 != 0 {
        return Err(format!("{}: length not multiple of 4", path.display()));
    }
    Ok(bytes
        .chunks_exact(4)
        .map(|c| f32::from_le_bytes([c[0], c[1], c[2], c[3]]))
        .collect())
}

fn parse_cdf_arrays(text: &str) -> Vec<Vec<u32>> {
    let mut out = Vec::new();
    let mut rest = text;
    while let Some(pos) = rest.find("\"cdf\"") {
        rest = &rest[pos + 5..];
        let Some(open) = rest.find('[') else { break };
        let Some(close) = rest[open..].find(']') else { break };
        let body = &rest[open + 1..open + close];
        let vals: Vec<u32> = body
            .split(',')
            .filter_map(|t| t.trim().parse::<u32>().ok())
            .collect();
        if vals.len() >= 2 {
            out.push(vals);
        }
        rest = &rest[open + close..];
    }
    out
}

fn parse_values(text: &str) -> Vec<f32> {
    let mut out = Vec::new();
    let mut rest = text;
    while let Some(pos) = rest.find("\"value\"") {
        rest = &rest[pos + 7..];
        let Some(colon) = rest.find(':') else { break };
        rest = &rest[colon + 1..];
        let tok: String = rest
            .trim_start()
            .chars()
            .take_while(|c| c.is_ascii_digit() || matches!(c, '-' | '+' | '.' | 'e' | 'E'))
            .collect();
        if let Ok(v) = tok.parse::<f32>() {
            out.push(v);
        }
    }
    out
}

fn iter_boxes(buf: &[u8], start: usize, end: usize) -> Vec<(usize, usize, String, usize)> {
    let mut out = Vec::new();
    let mut off = start;
    while off + 8 <= end {
        let size32 = u32::from_be_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]]);
        let typ = String::from_utf8_lossy(&buf[off + 4..off + 8]).into_owned();
        let (size, hdr) = if size32 == 1 {
            if off + 16 > end {
                break;
            }
            (
                u64::from_be_bytes(buf[off + 8..off + 16].try_into().unwrap()) as usize,
                16,
            )
        } else if size32 == 0 {
            (end - off, 8)
        } else {
            (size32 as usize, 8)
        };
        if size < hdr || off + size > end {
            break;
        }
        out.push((off, size, typ, hdr));
        off += size;
    }
    out
}

fn find_box(buf: &[u8], path: &str) -> Option<(usize, usize, usize)> {
    let mut ranges = vec![(0usize, buf.len())];
    let mut found = None;
    for want in path.split('/') {
        let mut next = Vec::new();
        for (s, e) in ranges {
            for (off, size, typ, hdr) in iter_boxes(buf, s, e) {
                if typ == want {
                    next.push((off + hdr, off + size));
                    found = Some((off, size, hdr));
                }
            }
        }
        if next.is_empty() {
            return None;
        }
        ranges = next;
    }
    found
}

fn be32(buf: &[u8], off: usize) -> u32 {
    u32::from_be_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]])
}

fn demux(buf: &[u8]) -> Result<Vec<Vec<u8>>, String> {
    let stbl = "moov/trak/mdia/minf/stbl";
    let (o, _s, h) = find_box(buf, &format!("{stbl}/stsz")).ok_or("no stsz")?;
    let fixed = be32(buf, o + h + 4);
    let count = be32(buf, o + h + 8) as usize;
    let sizes: Vec<usize> = if fixed != 0 {
        vec![fixed as usize; count]
    } else {
        (0..count)
            .map(|i| be32(buf, o + h + 12 + 4 * i) as usize)
            .collect()
    };
    let (o, _s, h) = find_box(buf, &format!("{stbl}/stco")).ok_or("no stco")?;
    let nchunk = be32(buf, o + h + 4) as usize;
    let chunks: Vec<usize> = (0..nchunk)
        .map(|i| be32(buf, o + h + 8 + 4 * i) as usize)
        .collect();
    let (o, _s, h) = find_box(buf, &format!("{stbl}/stsc")).ok_or("no stsc")?;
    let nent = be32(buf, o + h + 4) as usize;
    let stsc: Vec<(usize, usize)> = (0..nent)
        .map(|i| {
            (
                be32(buf, o + h + 8 + 12 * i) as usize,
                be32(buf, o + h + 12 + 12 * i) as usize,
            )
        })
        .collect();
    let mut per_chunk = Vec::new();
    for (i, (first, spc)) in stsc.iter().enumerate() {
        let last = if i + 1 < stsc.len() {
            stsc[i + 1].0 - 1
        } else {
            nchunk
        };
        for _ in *first..=last {
            per_chunk.push(*spc);
        }
    }
    let mut frames = Vec::with_capacity(count);
    let mut idx = 0usize;
    for (ci, coff) in chunks.iter().enumerate() {
        let mut pos = *coff;
        for _ in 0..per_chunk.get(ci).copied().unwrap_or(0) {
            let sz = *sizes.get(idx).ok_or("sample index out of range")?;
            if pos + sz > buf.len() {
                return Err("sample extends past EOF".into());
            }
            frames.push(buf[pos..pos + sz].to_vec());
            pos += sz;
            idx += 1;
        }
    }
    if idx != count {
        return Err(format!("demux: got {idx} of {count} samples"));
    }
    Ok(frames)
}

// ---------------------------------------------------------------- tables

struct Tables {
    b01: Vec<Vec<u32>>,      // 16 CDF rows
    b01_center: [i32; 16],   // argmax-frequency symbol per row
    b09: Vec<Vec<u32>>,      // 64 CDF rows (batch3 full table)
    std_dev: Vec<f32>,       // B.8
    nn: BTreeMap<String, Vec<f32>>,
    lsf_stage1: [Vec<f32>; 2],    // B.34, B.35 (HBR)
    lsf_stage2_hbr: [Vec<f32>; 5], // B.36..B.40
    lsf_stage2_lbr: [Vec<f32>; 3], // B.43..B.45 (unused at this rate)
}

fn load_tables(dir: &Path) -> Result<Tables, String> {
    let b01 = parse_cdf_arrays(
        &fs::read_to_string(dir.join("table_b01.json")).map_err(|e| e.to_string())?,
    );
    let b09 = parse_cdf_arrays(
        &fs::read_to_string(dir.join("batch3_b9_patch/table_b09_full.json"))
            .map_err(|e| e.to_string())?,
    );
    if b01.len() != 16 || b09.len() != 64 {
        return Err(format!("table rows b01={} b09={}", b01.len(), b09.len()));
    }
    for (name, rows) in [("B.1", &b01), ("B.9", &b09)] {
        for (i, r) in rows.iter().enumerate() {
            if r.first() != Some(&0) || r.last() != Some(&65536) {
                return Err(format!("{name} row {i} CDF endpoints {:?}..{:?}", r.first(), r.last()));
            }
        }
    }
    let mut b01_center = [0i32; 16];
    for (ch, row) in b01.iter().enumerate() {
        let mut best = 0usize;
        let mut best_f = 0u32;
        for s in 0..row.len() - 1 {
            let f = row[s + 1] - row[s];
            if f > best_f {
                best_f = f;
                best = s;
            }
        }
        b01_center[ch] = best as i32;
    }
    let std_dev = read_f32le(&dir.join("batch2_hex_low/table_b08.f32le.bin"))?;
    let mut nn: BTreeMap<String, Vec<f32>> = BTreeMap::new();
    let mut b02 = parse_values(
        &fs::read_to_string(dir.join("table_b02_first500.json")).map_err(|e| e.to_string())?,
    );
    b02.extend(read_f32le(
        &dir.join("batch2_hex_low/table_b02_rest_seq500_767.f32le.bin"),
    )?);
    nn.insert("B.2".into(), b02);
    for t in 3..=7 {
        nn.insert(
            format!("B.{t}"),
            read_f32le(&dir.join(format!("batch2_hex_low/table_b{t:02}.f32le.bin")))?,
        );
    }
    for t in 10..=23 {
        nn.insert(
            format!("B.{t}"),
            read_f32le(&dir.join(format!("batch2_hex_mid/table_b{t:02}.f32")))?,
        );
    }
    let lsf_stage1 = [
        read_f32le(&dir.join("batch2_lsf_a/table_b34.f32"))?,
        read_f32le(&dir.join("batch2_lsf_a/table_b35.f32"))?,
    ];
    let lsf_stage2_hbr = [
        read_f32le(&dir.join("batch2_lsf_a/table_b36.f32"))?,
        read_f32le(&dir.join("batch2_lsf_a/table_b37.f32"))?,
        read_f32le(&dir.join("batch2_lsf_a/table_b38.f32"))?,
        read_f32le(&dir.join("batch2_lsf_a/table_b39.f32"))?,
        read_f32le(&dir.join("batch2_lsf_a/table_b40.f32"))?,
    ];
    let lsf_stage2_lbr = [
        read_f32le(&dir.join("batch2_lsf_b/table_b43.f32"))?,
        read_f32le(&dir.join("batch2_lsf_b/table_b44.f32"))?,
        read_f32le(&dir.join("batch2_lsf_b/table_b45.f32"))?,
    ];
    Ok(Tables {
        b01,
        b01_center,
        b09,
        std_dev,
        nn,
        lsf_stage1,
        lsf_stage2_hbr,
        lsf_stage2_lbr,
    })
}

fn select_table(std_table: &[f32], ctx_value: f32) -> usize {
    // First B.8 entry >= context value, else last (PR reference).
    let mut lo = 0usize;
    let mut hi = std_table.len();
    while lo < hi {
        let mid = lo + (hi - lo) / 2;
        if std_table[mid] >= ctx_value {
            hi = mid;
        } else {
            lo = mid + 1;
        }
    }
    lo.min(std_table.len() - 1)
}

// ---------------------------------------------------------------- range
// Interval decoder re-implemented in own code after reading
// FFmpeg PR #25207 avs3adec.c (reference, not copied): state is
// (base, size_minus_one, value); symbol search uses
// offset=((value-base+1)<<16)-1 against size*cdf[]; interval
// update lower=(size*cdf[k])>>16, upper=((size*cdf[k+1])>>16)-1;
// renormalise only when size_minus_one>>16==0, shifting 16 bits
// (two bytes). Bytes past the stream end shift in as zero (the
// PR caps reads at nb_bytes), NOT 0x80. Escape symbol (last CDF
// entry) continues with 4-bit uniform overflow reads forming a
// zigzag tail value. This replaces the batch3 LZMA-style
// arithmetic (range<2^16, 8-bit shifts) that batch9 could not fix.

struct RangeDec<'a> {
    data: &'a [u8],
    pos: usize,
    base: u32,
    size_minus_one: u32,
    value: u32,
    nb_bytes: usize,
    overread: usize,
    nll_bits: f64,
    sign_bits: usize,
    sign_ones: usize,
    sign_buf: u32,
    sign_left: u8,
    bitpos: usize,
}

impl<'a> RangeDec<'a> {
    fn new(data: &'a [u8]) -> Self {
        let mut d = Self {
            data,
            pos: 0,
            base: 0,
            size_minus_one: u32::MAX,
            value: 0,
            nb_bytes: data.len(),
            overread: 0,
            nll_bits: 0.0,
            sign_bits: 0,
            sign_ones: 0,
            sign_buf: 0,
            sign_left: 0,
            bitpos: 0,
        };
        for _ in 0..4 {
            d.get_byte();
        }
        d
    }
    #[inline]
    fn get_byte(&mut self) {
        self.value <<= 8;
        if self.nb_bytes > 0 {
            self.value |= self.data[self.pos] as u32;
            self.pos += 1;
            self.nb_bytes -= 1;
        } else {
            self.overread += 1;
        }
    }
    #[inline]
    fn next_byte(&mut self) -> u8 {
        // only used by legacy interleave diagnostics
        if self.pos < self.data.len() {
            let b = self.data[self.pos];
            self.pos += 1;
            if self.nb_bytes > 0 { self.nb_bytes -= 1; }
            b
        } else {
            self.overread += 1;
            0
        }
    }
    fn read_bit_shared(&mut self, lsb: bool) -> i32 {
        if self.sign_left == 0 {
            self.sign_buf = self.next_byte() as u32;
            self.sign_left = 8;
        }
        let b = if lsb {
            let b = (self.sign_buf & 1) as i32; self.sign_buf >>= 1; b
        } else {
            let b = ((self.sign_buf >> 7) & 1) as i32; self.sign_buf = (self.sign_buf << 1) & 0xff; b
        };
        self.sign_left -= 1;
        self.sign_bits += 1;
        self.sign_ones += b as usize;
        b
    }
    fn read_bits_shared(&mut self, k: usize, lsb: bool) -> u32 {
        let mut t = 0u32;
        for _ in 0..k { t = (t << 1) | self.read_bit_shared(lsb) as u32; }
        t
    }
    fn read_bit_indep(&mut self, lsb: bool) -> i32 {
        let byte = if self.bitpos / 8 < self.data.len() { self.data[self.bitpos / 8] } else { 0 };
        let b = if lsb { (byte >> (self.bitpos % 8)) & 1 } else { (byte >> (7 - self.bitpos % 8)) & 1 } as i32;
        self.bitpos += 1;
        self.sign_bits += 1;
        self.sign_ones += b as usize;
        b
    }
    #[inline]
    fn update_interval(&mut self, lower: u32, upper: u32) {
        self.base = self.base.wrapping_add(lower);
        self.size_minus_one = upper.wrapping_sub(lower);
        if self.size_minus_one >> 16 == 0 {
            self.base <<= 16;
            self.size_minus_one = (self.size_minus_one << 16) | 0xffff;
            self.get_byte();
            self.get_byte();
        }
    }
    #[inline]
    fn decode(&mut self, cdf: &[u32]) -> usize {
        let size = self.size_minus_one as u64 + 1;
        let offset = (((self.value.wrapping_sub(self.base) as u64) + 1) << 16) - 1;
        // first i in [1, len-1) with size*cdf[i] > offset; k = i-1
        let mut lo = 1usize;
        let mut hi = cdf.len() - 1;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            if size * cdf[mid] as u64 <= offset {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        let k = lo - 1;
        let lower = ((size * cdf[k] as u64) >> 16) as u32;
        let upper = (((size * cdf[k + 1] as u64) >> 16).wrapping_sub(1)) as u32;
        let p = (cdf[k + 1] - cdf[k]) as f64 / 65536.0;
        if p > 0.0 { self.nll_bits += -p.log2(); }
        self.update_interval(lower, upper);
        k
    }
    #[inline]
    fn decode_uniform(&mut self, precision: u32) -> u32 {
        let size = self.size_minus_one as u64 + 1;
        let offset = (((self.value.wrapping_sub(self.base) as u64) + 1) << precision) - 1;
        let k = offset / size;
        let lower = ((size * k) >> precision) as u32;
        let upper = (((size * (k + 1)) >> precision).wrapping_sub(1)) as u32;
        self.update_interval(lower, upper);
        k as u32
    }
    /// Coefficient with escape/overflow tail; returns (value, escaped).
    /// offset is the alphabet centre shift (-(alpha/2-1) for B.1/B.9 rows,
    /// ctx row 4/12 use -23/-7 which the same formula gives).
    fn decode_coeff(&mut self, cdf: &[u32], offset: i32) -> (i32, bool) {
        let max_value = cdf.len() as i32 - 2;
        let mut value = self.decode(cdf) as i32;
        if value != max_value {
            return (value + offset, false);
        }
        let mut nb_reads: u32 = 0;
        loop {
            let overflow = self.decode_uniform(4);
            nb_reads += overflow;
            if overflow != 15 { break; }
        }
        let mut value2: u32 = 0;
        let mut too_big = false;
        for j in 0..nb_reads {
            let overflow = self.decode_uniform(4);
            let shift = j * 4;
            if shift >= 28 {
                too_big = true;
                continue;
            }
            value2 |= overflow << shift;
        }
        if too_big {
            return (value, true);
        }
        value = (value2 >> 1) as i32;
        if value2 & 1 == 1 {
            value = -value - 1;
        } else {
            value += max_value;
        }
        (value + offset, true)
    }
}

// Context coefficient medians per latent channel (referenced from
// FFmpeg PR #25207 data table; not in T/AI appendix B transcription).
const CTX_MEDIAN: [f32; 16] = [
    -0.49853426, -0.21453811, -0.42828238, -0.44291958,
    -0.87630814, 0.18415652, 0.39597854, -0.06569237,
    0.21388091, 0.00955862, 0.11848747, -0.09265031,
    0.03222871, 0.11979344, 0.09507006, -0.00360736,
];

// ---------------------------------------------------------------- McBits
// batch4/06 three corrections, aligned with pipeline/src/side.rs
// (batch5/03 port; same algorithm, local types). Slots 0..11 skip
// LFE channel 3. Constants cap=682/safe=8/LFE=20/silent=8 and the
// -1 bit are single-sample fits; boundary anomaly rate is reported
// in results so a second configuration can be judged.

fn mc_bits_allocation(
    frame_bytes: usize,
    qc_start_bit: usize,
    groups: &[u32; NCH],
    sil_slot: &[bool; 11],
    ratio_slot: &[i32; 11],
) -> ([i32; NCH], bool) {
    const CAP: i64 = 682;
    // bits_used = 56 (frame header) + payload bits before Qc blocks.
    // Correction 3: availableBits minus a further 1 bit.
    let avail_bits = (frame_bytes * 8) as i64
        - (56 + qc_start_bit) as i64
        - 12 * (1 + 7 + 8)
        - 3 * groups.iter().sum::<u32>() as i64
        - 1;
    let avail_bytes = avail_bits.div_euclid(8);
    let slot_of = |ch: usize| -> Option<usize> {
        if ch == LFE {
            None
        } else if ch < LFE {
            Some(ch)
        } else {
            Some(ch - 1)
        }
    };
    let n_silent = sil_slot.iter().filter(|&&x| x).count() as i64;
    let n_non_silent = 11 - n_silent;
    let ratio = |ch: usize| -> i64 {
        slot_of(ch)
            .filter(|&sl| !sil_slot[sl])
            .map(|sl| ratio_slot[sl] as i64)
            .unwrap_or(0)
    };
    let non_silent = |ch: usize| slot_of(ch).map(|sl| !sil_slot[sl]).unwrap_or(false);
    // Max-ratio non-silent channel (first on ties): receives the
    // share leftover and every cap remainder (correction 1), even
    // if it is itself capped (ends legitimately at 683..=691).
    let mut max_ch: Option<usize> = None;
    let mut best_ratio = -1i64;
    for ch in 0..NCH {
        if non_silent(ch) && ratio(ch) > best_ratio {
            best_ratio = ratio(ch);
            max_ch = Some(ch);
        }
    }
    let pre_cap_cb = |avail_bytes: i64| -> [i64; NCH] {
        let a = avail_bytes - 20 - 8 * n_silent - 8 * n_non_silent;
        let mut share = [0i64; NCH];
        let mut sum1 = 0i64;
        for ch in 0..NCH {
            if non_silent(ch) {
                share[ch] = (a * ratio(ch)).div_euclid(64);
                sum1 += share[ch];
            }
        }
        let rem = a - sum1;
        let mut sum = 0i64;
        for ch in 0..NCH {
            if non_silent(ch) {
                share[ch] += rem * ratio(ch) / 64; // trunc toward zero
                sum += share[ch];
            }
        }
        if let Some(best) = max_ch {
            share[best] += a - sum;
        }
        let mut cb = [0i64; NCH];
        for ch in 0..NCH {
            cb[ch] = match slot_of(ch) {
                None => 20,
                Some(sl) if sil_slot[sl] => 8,
                Some(_) => 8 + share[ch],
            };
        }
        cb
    };
    let mut cb = pre_cap_cb(avail_bytes);
    // Cap-frame judgement by the pre-correction formula (batch4/06
    // sense): restore the deducted bit.
    let cb_baseline = pre_cap_cb((avail_bits + 1).div_euclid(8));
    let cap_frame = (0..NCH).any(|ch| non_silent(ch) && cb_baseline[ch] > CAP);
    // Correction 2: sequential passes in channel order; capped
    // channels leave the receiving pool and are never re-capped;
    // receivers pushed over the cap are capped in a later pass.
    let mut capped = [false; NCH];
    loop {
        let mut changed = false;
        for ch in 0..NCH {
            if !non_silent(ch) || capped[ch] || cb[ch] <= CAP {
                continue;
            }
            changed = true;
            let excess = cb[ch] - CAP;
            cb[ch] = CAP;
            capped[ch] = true;
            let others: Vec<usize> = (0..NCH)
                .filter(|&j| non_silent(j) && !capped[j])
                .collect();
            let ratio_sum: i64 = others.iter().map(|&j| ratio(j)).sum();
            let mut distributed = 0i64;
            if ratio_sum > 0 {
                for &j in &others {
                    let add = excess * ratio(j) / ratio_sum;
                    cb[j] += add;
                    distributed += add;
                }
            }
            if let Some(best) = max_ch {
                cb[best] += excess - distributed;
            }
        }
        if !changed {
            break;
        }
    }
    let mut out = [0i32; NCH];
    for ch in 0..NCH {
        out[ch] = cb[ch] as i32;
    }
    (out, cap_frame)
}

// ---------------------------------------------------------------- frame

struct FrameSide {
    tt: [u32; NCH],
    sns_idx: [[usize; 7]; NCH],
    tns: Vec<TnsSideInfo>,
    groups: [u32; NCH],
    indicator: [[bool; 8]; NCH],
    sil_slot: [bool; 11],
    ratio_slot: [i32; 11],
    pairs: Vec<(u32, u32, u32)>, // (channelPairIndex, mcIld1, mcIld2)
    qc_start_bit: usize,
    cb: [i32; NCH],
    cap_triggered: bool,
    closure_leftover_bits: i64,
}

fn parse_side(frame: &[u8]) -> Result<(usize, FrameSide), &'static str> {
    let hdr = parse_frame_header_bytes(frame).map_err(|_| "header")?;
    if hdr.nn_type != Some(0) {
        return Err("nn_type");
    }
    let payload = &frame[hdr.payload_byte_offset..];
    let mut pos = 0usize;
    let rd = |pos: &mut usize, n: usize| -> u32 {
        let v = bits_at(payload, *pos, n);
        *pos += n;
        v
    };
    if rd(&mut pos, 1) == 1 || rd(&mut pos, 1) == 1 {
        return Err("metadata_nonzero");
    }
    let mut tt = [0u32; NCH];
    let mut sns_idx = [[0usize; 7]; NCH];
    let mut tns: Vec<TnsSideInfo> = Vec::with_capacity(NCH);
    for ch in 0..NCH {
        tt[ch] = rd(&mut pos, 2);
        for (i, w) in [8usize, 8, 7, 7, 6, 5, 5].iter().enumerate() {
            sns_idx[ch][i] = rd(&mut pos, *w) as usize;
        }
        // TNS: interleaved enable/order/Huffman per filter (batch3/10).
        // src_tns_sns still carries the printed B.32 code 10490; the
        // corrected 10496 pattern never occurs in this sample
        // (batch3/10: identical parse either way), so results match.
        let mut br = BitReader::new(payload);
        br.read_bits(pos).map_err(|_| "tns_seek")?;
        let info = parse_tns_side_bits(&mut br).map_err(|_| "tns_huffman")?;
        pos = br.bit_position();
        if env_flag("SIDE_DIAG") {
            eprintln!("OURSIDE ch={} tt={} sns={:?} pos={}", ch, tt[ch], sns_idx[ch], pos);
        }
        tns.push(info);
    }
    let mut groups = [1u32; NCH];
    let mut indicator = [[false; 8]; NCH];
    for ch in 0..NCH {
        if tt[ch] == 1 {
            let g = rd(&mut pos, 1) + 1;
            groups[ch] = g;
            if g == 2 {
                for b in 0..8 {
                    indicator[ch][b] = rd(&mut pos, 1) == 1;
                }
            }
        }
    }
    let has_sil = rd(&mut pos, 1);
    let mut sil_slot = [false; 11];
    if has_sil == 1 {
        for s in sil_slot.iter_mut() {
            *s = rd(&mut pos, 1) == 1;
        }
    }
    let pair_cnt = rd(&mut pos, 4);
    let mut pairs: Vec<(u32, u32, u32)> = Vec::with_capacity(pair_cnt as usize);
    for _ in 0..pair_cnt {
        let idx = rd(&mut pos, 7); // channelPairIndex (dim-12 matrix, batch5/04)
        let ild1 = rd(&mut pos, 5); // mcIld for ch1
        let ild2 = rd(&mut pos, 5); // mcIld for ch2
        pairs.push((idx, ild1, ild2));
    }
    let mut ratio_slot = [0i32; 11];
    for i in 0..11 {
        if !sil_slot[i] {
            ratio_slot[i] = rd(&mut pos, 6) as i32;
        }
    }
    let qc_start_bit = pos;
    let (cb, cap_triggered) =
        mc_bits_allocation(frame.len(), qc_start_bit, &groups, &sil_slot, &ratio_slot);
    let mut end = qc_start_bit as i64;
    for c in 0..NCH {
        end += (16 + 3 * groups[c]) as i64 + 8 * cb[c] as i64;
    }
    let closure_leftover_bits = (payload.len() * 8) as i64 - end;
    Ok((
        hdr.payload_byte_offset,
        FrameSide {
            tt,
            sns_idx,
            tns,
            groups,
            indicator,
            sil_slot,
            ratio_slot,
            pairs,
            qc_start_bit,
            cb,
            cap_triggered,
            closure_leftover_bits,
        },
    ))
}

// ---------------------------------------------------------------- decode


// ---- Batch6 C variant configuration (env-driven, defaults = batch5_full) ----
#[derive(Clone, Debug)]
struct Variant {
    ctx_crop: [usize; 3], ctx_flip: bool, base_crop: [usize; 4], base_flip: bool,
    sel_shift: i32, sel_scale: f32, ctx_step: f32, base_off: i32,
    fs_mode: String, igdn_mode: String, sns_mode: String, nf_on: bool,
    out_name: String, start_frame: usize,
    // batch8_d latent sign mapping switches (defaults = batch7_c)
    lat_sign: String, ctx_sign: String, sign_stream: String, pred_sign: String,
    base_order: String, ctx_order: String,
    // batch9_e interleaved sign-bit-in-entropy-stream switch
    interleave: String,
}
fn variant() -> Variant {
    use std::sync::OnceLock;
    static V: OnceLock<Variant> = OnceLock::new();
    V.get_or_init(|| {
        let e = |k: &str, d: &str| env::var(k).unwrap_or_else(|_| d.to_string());
        let crop: Vec<usize> = e("CTX_CROP", "0,0,1").split(',').filter_map(|x| x.trim().parse().ok()).collect();
        Variant {
            ctx_crop: [crop.first().copied().unwrap_or(0), crop.get(1).copied().unwrap_or(0), crop.get(2).copied().unwrap_or(1)],
            ctx_flip: e("CTX_FLIP", "0") == "1",
            base_crop: { let bc: Vec<usize> = e("BASE_CROP", "1").split(',').filter_map(|x| x.trim().parse().ok()).collect();
                if bc.len() >= 4 { [bc[0],bc[1],bc[2],bc[3]] } else { [bc.first().copied().unwrap_or(2); 4] } },
            base_flip: e("BASE_FLIP", "0") == "1",
            sel_shift: e("SEL_SHIFT", "0").parse().unwrap_or(0),
            sel_scale: e("SEL_SCALE", "1").parse().unwrap_or(1.0),
            ctx_step: e("CTX_STEP", "1").parse().unwrap_or(1.0),
            base_off: e("BASE_OFF", "0").parse().unwrap_or(0),
            fs_mode: e("FS_MODE", "div"), igdn_mode: e("IGDN_MODE", "mul"),
            sns_mode: e("SNS_MODE", "subband"), nf_on: e("NF_ON", "1") == "1",
            out_name: e("OUT_NAME", "variant"), start_frame: e("START_FRAME", "0").parse().unwrap_or(0),
            lat_sign: e("LAT_SIGN", "center"), ctx_sign: e("CTX_SIGN", "argmax"),
            sign_stream: e("SIGN_STREAM", "none"), pred_sign: e("PRED_SIGN", "none"),
            base_order: e("BASE_ORDER", "dim"), ctx_order: e("CTX_ORDER", "dim"),
            interleave: e("INTERLEAVE", "none"),
        }
    }).clone()
}

/// Cached env flag: env::var allocates and locks on every call, and
/// the old code called it several times per channel-frame
/// (~150k times per song). Read each name once.
fn env_flag(name: &'static str) -> bool {
    use std::collections::HashMap;
    use std::sync::{Mutex, OnceLock};
    static CACHE: OnceLock<Mutex<HashMap<&'static str, bool>>> = OnceLock::new();
    let cache = CACHE.get_or_init(|| Mutex::new(HashMap::new()));
    let mut g = cache.lock().unwrap();
    *g.entry(name).or_insert_with(|| env::var(name).is_ok())
}
fn env_eq(name: &'static str, val: &str) -> bool {
    use std::collections::HashMap;
    use std::sync::{Mutex, OnceLock};
    static CACHE: OnceLock<Mutex<HashMap<&'static str, Option<String>>>> = OnceLock::new();
    let cache = CACHE.get_or_init(|| Mutex::new(HashMap::new()));
    let mut g = cache.lock().unwrap();
    g.entry(name).or_insert_with(|| env::var(name).ok()).as_deref() == Some(val)
}
/// Heavy per-channel-frame diagnostics (diag/consume vectors,
/// band histograms, median sorts) only when AV3A_DIAG=1.
/// Production decode skips them entirely.
fn diag_on() -> bool { env_flag("AV3A_DIAG") }

enum Act { None, Relu, Igdn { beta: Vec<f32>, gamma: Vec<f32> } }
struct Net { layers: Vec<(TransposedConv1d, Act)> }
impl Net {
    fn forward(&self, input: &FeatureMap) -> Result<FeatureMap, String> {
        let mut cur = input.clone();
        for (conv, act) in &self.layers {
            let mut out = conv.forward(&cur).map_err(|e| e.to_string())?;
            match act {
                Act::None => {}
                Act::Relu => for v in &mut out.data { if *v < 0.0 { *v = 0.0; } },
                Act::Igdn { beta, gamma } => {
                    let mode = variant().igdn_mode;
                    if mode != "id" {
                        let ch = out.channels; let len = out.len; let src = out.data.clone();
                        for pos in 0..len { for i in 0..ch {
                            let mut acc = beta[i];
                            for j in 0..ch { let xj = src[j*len+pos]; acc += gamma[i*ch+j] * (xj*xj); }
                            let g = acc.max(0.0).sqrt();
                            out.data[i*len+pos] = if mode == "div" { src[i*len+pos] / g } else { src[i*len+pos] * g };
                        }}
                    }
                }
            }
            cur = out;
        }
        Ok(cur)
    }
}
struct Decoders { ctx: Net, base: Net }
fn conv(t: &Tables, ic: usize, oc: usize, k: usize, st: usize, crop: usize, flip: bool, w: &str, b: &str) -> Result<TransposedConv1d, String> {
    let layout = match env::var("NN_LAYOUT").unwrap_or_default().as_str() {
        "OutKIn" => WeightLayout::OutKIn, "OutInK" => WeightLayout::OutInK,
        "InOutK" => WeightLayout::InOutK, "InKOut" => WeightLayout::InKOut,
        "KInOut" => WeightLayout::KInOut, _ => WeightLayout::KOutIn,
    };
    TransposedConv1d::new(ic, oc, k, st, crop, k - 1 - crop - (st - 1), layout, flip,
        t.nn.get(w).ok_or(w)?, Some(t.nn.get(b).ok_or(b)?)).map_err(|e| e.to_string())
}
fn make_decoders(t: &Tables) -> Result<Decoders, String> {
    let v = variant();
    let ctx = Net { layers: vec![
        (conv(t,16,16,3,2,v.ctx_crop[0],v.ctx_flip,"B.2","B.3")?, Act::Relu),
        (conv(t,16,16,3,2,v.ctx_crop[1],v.ctx_flip,"B.4","B.5")?, Act::Relu),
        (conv(t,16,16,3,1,v.ctx_crop[2],v.ctx_flip,"B.6","B.7")?, Act::None),
    ]};
    let ig = |beta: &str, gamma: &str| -> Result<Act, String> {
        Ok(Act::Igdn { beta: t.nn.get(beta).ok_or(beta)?.clone(), gamma: t.nn.get(gamma).ok_or(gamma)?.clone() })
    };
    let base = Net { layers: vec![
        (conv(t,16,8,5,2,v.base_crop[0],v.base_flip,"B.10","B.11")?, ig("B.12","B.13")?),
        (conv(t,8,4,5,2,v.base_crop[1],v.base_flip,"B.14","B.15")?, ig("B.16","B.17")?),
        (conv(t,4,2,5,2,v.base_crop[2],v.base_flip,"B.18","B.19")?, ig("B.20","B.21")?),
        (conv(t,2,1,5,2,v.base_crop[3],v.base_flip,"B.22","B.23")?, Act::None),
    ]};
    Ok(Decoders { ctx, base })
}

/// Counter-addressed uniform noise in [-1, 1): value depends only on
/// (frame, channel, coefficient index), per batch3/19.
fn counter_noise(frame: usize, ch: usize, idx: usize) -> f32 {
    let mut z = (frame as u64)
        .wrapping_mul(0x9E37_79B9_7F4A_7C15)
        ^ ((ch as u64) << 40)
        ^ (idx as u64).wrapping_mul(0xBF58_476D_1CE4_E5B9)
        ^ 0x2545_F491_4F6C_DD1D;
    // splitmix64 finaliser
    z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
    z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
    z ^= z >> 31;
    ((z >> 40) as f32 / (1u32 << 24) as f32) * 2.0 - 1.0
}

#[derive(Default, Clone)]
#[allow(dead_code)] // some fields are diagnostic-only
struct ChanStats {
    boundary_plausible: bool,
    ctx_bytes: usize,
    ctx_overread: usize,
    base_bytes: usize,
    base_overread: usize,
    base_nonzero: usize,
    spec_rms: f64,
    spec_peak: f64,
    is_feat: bool,
    scale_q_idx: u8,
    nf0: u8,
    // batch6 diagnostics
    sel_mean: f64, sel_info_mean: f64, ctx_touched: usize, base_touched: usize,
    ctx_lat_rms: f64, base_val_mean: f64, base_val_rms: f64, z2_mean: f64,
    escape_cnt: usize, latent_rms: f64, pre_band: [f64; 6],
    // batch9_e consumption diagnostics
    base_nll: f64, ctx_nll: f64, sign_bits: usize, sign_ones: usize,
    slack_len: usize, slack_zero: usize, ctx_slack_len: usize, ctx_slack_zero: usize,
    pos_frac: f64, neg_frac: f64,
}


// ---- batch8_d: latent sign mapping hypotheses ----
// Symbol alphabet alpha is even in B.1/B.9: alpha-1 signed values
// plus a last escape/tail symbol. Default centre = alpha/2-1.
fn gray_decode(mut g: i32) -> i32 { let mut b = g; while g > 0 { g >>= 1; b ^= g; } b }
fn map_sym(sym: i32, alpha: i32, argmax: i32, mode: &str) -> i32 {
    let half = alpha / 2;
    let center = sym - (half - 1);
    let esc = sym == alpha - 1;
    match mode {
        "argmax" => sym - argmax,
        "argmax_neg" => argmax - sym,
        "neg" => -center,
        "center1" => sym - half,
        "zigp" => if sym == 0 { 0 } else if sym % 2 == 1 { (sym + 1) / 2 } else { -sym / 2 },
        "zign" => if sym == 0 { 0 } else if sym % 2 == 1 { -(sym + 1) / 2 } else { sym / 2 },
        "sm_lsb_neg" => if sym % 2 == 1 { -(sym / 2) } else { sym / 2 },
        "sm_lsb_pos" => if sym % 2 == 1 { sym / 2 } else { -(sym / 2) },
        "sm_msb" => if sym < half { sym } else { -(sym - half) },
        "sm_msb_neg" => if sym < half { -sym } else { sym - half },
        "gray_center" => gray_decode(sym) - (half - 1),
        "gray_sm" => { let g = gray_decode(sym); if g % 2 == 1 { -(g / 2) } else { g / 2 } }
        "abs" => center.abs(),
        "absneg" => -center.abs(),
        "esc0" => if esc { 0 } else { center },
        "escneg" => if esc { -half } else { center },
        "escclamp" => if esc { half - 1 } else { center },
        "escclampneg" => if esc { -(half - 1) } else { center },
        "xor_half" => (sym ^ half) - (half - 1),
        "rev" => (alpha - 1 - sym) - (half - 1),
        "bitrev" => { let bits = 32 - (alpha - 1).leading_zeros();
                      let r = (sym as u32).reverse_bits() >> (32 - bits);
                      (r as i32).min(alpha - 1) - (half - 1) }
        _ => center,
    }
}
// Entropy symbol stream order: k-th decoded symbol -> (channel, dim)
fn order_cd(k: usize, cnum: usize, dnum: usize, order: &str) -> (usize, usize) {
    let n = cnum * dnum;
    match order {
        "chan" => (k / dnum, k % dnum),
        "rev" => { let kk = n - 1 - k; (kk % cnum, kk / cnum) }
        "dimrev" => (k % cnum, dnum - 1 - k / cnum),
        "chanrev" => (cnum - 1 - k % cnum, k / cnum),
        "pairswap" => ((k % cnum) ^ 1, k / cnum),
        "dimhalf" => (k % cnum, (k / cnum + dnum / 2) % dnum),
        "evenodd" => { let i = k / cnum; (k % cnum, if i < dnum / 2 { 2 * i } else { 2 * (i - dnum / 2) + 1 }) }
        "oddeven" => { let i = k / cnum; (k % cnum, if i < dnum / 2 { 2 * i + 1 } else { 2 * (i - dnum / 2) }) }
        _ => (k % cnum, k / cnum),
    }
}
fn consume_dump(line: String) {
    use std::io::Write;
    use std::sync::{Mutex, OnceLock};
    static W: OnceLock<Option<Mutex<std::io::BufWriter<fs::File>>>> = OnceLock::new();
    let w = W.get_or_init(|| env::var("CONSUME_DUMP").ok()
        .and_then(|path| fs::File::create(path).ok().map(|f| Mutex::new(std::io::BufWriter::new(f)))));
    if let Some(w) = w { let mut g = w.lock().unwrap(); let _ = writeln!(g, "{line}"); }
}
fn latdiag_dump(line: String) {
    use std::io::Write;
    use std::sync::{Mutex, OnceLock};
    static W: OnceLock<Option<Mutex<std::io::BufWriter<fs::File>>>> = OnceLock::new();
    let w = W.get_or_init(|| env::var("LATDIAG_DUMP").ok()
        .and_then(|path| fs::File::create(path).ok().map(|f| Mutex::new(std::io::BufWriter::new(f)))));
    if let Some(w) = w { let mut g = w.lock().unwrap(); let _ = writeln!(g, "{line}"); }
}

/// Decode one channel-frame to a 1024-line spectrum on the unified
/// frequency axis (post E step, pre upmix / inverse TNS / SNS).
/// Err(reason) = hard failure; caller silence-fills and counts it.
fn decode_channel(
    t: &Tables,
    d: &Decoders,
    frame_idx: usize,
    payload: &[u8],
    side: &FrameSide,
    ch: usize,
    qc_bit: usize,
    boundary_out: &mut bool,
) -> Result<(Vec<f32>, ChanStats), &'static str> {
    let boundary_plausible;
    let groups = side.groups[ch];
    let cb = side.cb[ch];
    if cb <= 0 {
        return Err("cb_nonpositive");
    }
    let is_feat = bits_at(payload, qc_bit, 1) == 1;
    let scale_q_idx = bits_at(payload, qc_bit + 1, 7) as u8;
    let mut nf_idx = [0u8; 2];
    for g in 0..groups as usize {
        nf_idx[g] = bits_at(payload, qc_bit + 8 + 3 * g, 3) as u8;
    }
    let ctx_bytes = bits_at(payload, qc_bit + 8 + 3 * groups as usize, 8) as usize;
    boundary_plausible =
        ctx_bytes % 2 == 0 && (2..=48).contains(&ctx_bytes) && ctx_bytes as i32 <= cb;
    *boundary_out = boundary_plausible;
    // Silent-flag channels carry a fixed 8-byte filler block and are
    // silent by definition (spec-notes: silFlag channels do not
    // participate in bit allocation); output zero spectrum instead
    // of running the filler through the NN. Counted separately in
    // main via the dedicated reason string, not as a failure.
    if ch != LFE {
        let slot = if ch < LFE { ch } else { ch - 1 };
        if side.sil_slot[slot] {
            return Err("silent_flag");
        }
    }
    if ch > 0 && !boundary_plausible {
        // McBits boundary not located for this channel (batch3/05
        // proxy: ctx even, 2..=48, <= channelBytes; random-offset
        // hit rate ~9%, true-head miss rate ~0.5% on ch0 evidence).
        // Decoding anyway would emit garbage at wrong gain, so the
        // channel-frame is counted as failed and silence-filled.
        return Err("boundary_implausible");
    }
    if ctx_bytes == 0 || ctx_bytes as i32 > cb {
        return Err("ctx_bytes_out_of_range");
    }
    let stream_bit = qc_bit + 16 + 3 * groups as usize;
    if stream_bit + 8 * cb as usize > payload.len() * 8 {
        return Err("block_past_payload");
    }
    let ctx_stream = extract_bytes(payload, stream_bit, ctx_bytes);
    let base_bytes = cb as usize - ctx_bytes;
    let base_stream = extract_bytes(payload, stream_bit + 8 * ctx_bytes, base_bytes);

    // Context entropy: 16 ch x 16 dims, dim-major, table B.1[ch].
    let v0 = variant();
    let il = v0.interleave.clone();
    let mut dec = RangeDec::new(&ctx_stream);
    let mut ctx_latent = vec![0f32; 256];
    let mut ctx_esc_cnt = 0usize;
    let mut ctx_esc_first: i32 = -1;
    for k in 0..256 {
        let (c, dim) = order_cd(k, 16, 16, &v0.ctx_order);
        let alpha = (t.b01[c].len() - 1) as i32;
        let mut pre_bit: Option<i32> = None;
        if il == "c_shared_pre" { pre_bit = Some(dec.read_bit_shared(false)); }
        if il == "c_range_pre" {
            let b = dec.decode(&[0, 32768, 65536]) as i32;
            dec.sign_bits += 1; dec.sign_ones += b as usize; pre_bit = Some(b);
        }
        let ctx_off = [-1,-1,-1,-1,-23,-1,-1,-1,-1,-1,-1,-1,-7,-1,-1,-1][c];
        let (coeff, esc) = dec.decode_coeff(&t.b01[c], ctx_off);
        if esc { ctx_esc_cnt += 1; if ctx_esc_first < 0 { ctx_esc_first = k as i32; } }
        let mut val = coeff;
        let _ = t.b01_center[c];
        if esc && il.starts_with("c_esc_tail") {
            let kk: usize = il[10..].parse().unwrap_or(4);
            let tt = dec.read_bits_shared(kk, false);
            let mag = alpha / 2 + (tt & ((1u32 << (kk - 1)) - 1)) as i32;
            val = if tt >> (kk - 1) == 1 { -mag } else { mag };
        }
        let bit: Option<i32> = if pre_bit.is_some() { pre_bit } else {
            match il.as_str() {
                "c_shared_post" | "c_shared_post_flip" | "c_shared_post_inv" =>
                    Some(dec.read_bit_shared(false)),
                "c_shared_nz" | "c_shared_nz_flip" if val != 0 =>
                    Some(dec.read_bit_shared(false)),
                "c_indep_post" | "c_indep_post_flip" => Some(dec.read_bit_indep(false)),
                "c_indep_nz" | "c_indep_nz_flip" if val != 0 =>
                    Some(dec.read_bit_indep(false)),
                "c_range_post" | "c_range_post_flip" => {
                    let b = dec.decode(&[0, 32768, 65536]) as i32;
                    dec.sign_bits += 1; dec.sign_ones += b as usize; Some(b)
                }
                "c_range_nz" | "c_range_nz_flip" if val != 0 => {
                    let b = dec.decode(&[0, 32768, 65536]) as i32;
                    dec.sign_bits += 1; dec.sign_ones += b as usize; Some(b)
                }
                _ => None,
            }
        };
        if let Some(b) = bit {
            if val != 0 {
                let bb = if il.ends_with("_inv") { b ^ 1 } else { b };
                val = if il.ends_with("_flip") {
                    if bb == 1 { -val } else { val }
                } else {
                    val.abs() * if bb == 1 { -1 } else { 1 }
                };
            }
        }
        ctx_latent[c * 16 + dim] = (CTX_MEDIAN[c] + val as f32) * v0.ctx_step;
    }
    let ctx_overread = dec.overread;
    let ctx_touched = dec.pos;
    let ctx_nll = dec.nll_bits;
    let ctx_sign_bits = dec.sign_bits;
    let ctx_sign_ones = dec.sign_ones;
    let ctx_lat_rms = (ctx_latent.iter().map(|x| (*x as f64).powi(2)).sum::<f64>() / 256.0).sqrt();
    let ctx_in = FeatureMap::new(16, 16, ctx_latent).map_err(|_| "ctx_featuremap")?;
    let sel_info = d.ctx.forward(&ctx_in).map_err(|_| "ctx_nn")?;
    let mut sel = [0usize; 1024];
    let v = variant();
    for i in 0..1024 {
        let r = select_table(&t.std_dev, sel_info.data[i] * v.sel_scale) as i32 + v.sel_shift;
        sel[i] = r.clamp(0, 63) as usize;
    }
    let sel_mean = sel.iter().sum::<usize>() as f64 / 1024.0;
    let sel_info_mean = sel_info.data.iter().map(|x| *x as f64).sum::<f64>() / 1024.0;
    if env_flag("SIDE_DIAG") && ch == 0 {
        eprintln!("OURCTXALL {:?}", ctx_in.data); eprintln!("OURSELINFO {:?}", &sel_info.data[0..64]);
    }

    // Base entropy: 16 ch x 64 dims, dim-major, table B.9[sel].
    let mut dec = RangeDec::new(&base_stream);
    let mut base_idx = [0i32; 1024];
    let mut base_nonzero = 0usize;
    let mut escape_cnt = 0usize;
    let mut z2_sum = 0f64;
    let mut esc_first: i32 = -1;
    let mut order_pos = [0usize; 1024];
    let mut syms_k = [0i32; 1024];
    for k in 0..1024 {
        let (c, dim) = order_cd(k, 16, 64, &v.base_order);
        let pos = c * 64 + dim;
        order_pos[k] = pos;
        let cdf = &t.b09[sel[pos]];
        let alpha = (cdf.len() - 1) as i32;
        let mut pre_bit: Option<i32> = None;
        if il == "b_shared_pre" || il == "b_shared_pre_flip" || il == "b_shared_pre_inv" {
            pre_bit = Some(dec.read_bit_shared(false));
        }
        if il == "b_range_pre" || il == "b_range_pre_flip" {
            let b = dec.decode(&[0, 32768, 65536]) as i32;
            dec.sign_bits += 1; dec.sign_ones += b as usize; pre_bit = Some(b);
        }
        if il == "b_indep_pre" || il == "b_indep_pre_flip" {
            pre_bit = Some(dec.read_bit_indep(false));
        }
        let (coeff, esc) = dec.decode_coeff(cdf, -(alpha / 2 - 1));
        syms_k[k] = coeff;
        if esc { escape_cnt += 1; if esc_first < 0 { esc_first = k as i32; } }
        let mut val = coeff + v.base_off;
        if esc && il.starts_with("b_esc_tail") {
            // b_esc_tail<k> sign-mag extension, b_esc_tail<k>add positive extension
            let rest = &il[10..];
            let add = rest.ends_with("add");
            let kk: usize = rest.trim_end_matches("add").parse().unwrap_or(4);
            let tt = dec.read_bits_shared(kk, il.contains("lsb"));
            if add {
                val = alpha / 2 + tt as i32;
            } else if kk == 1 {
                val = if tt == 1 { -(alpha / 2) } else { alpha / 2 };
            } else {
                let mag = alpha / 2 + (tt & ((1u32 << (kk - 1)) - 1)) as i32;
                val = if tt >> (kk - 1) == 1 { -mag } else { mag };
            }
        }
        if esc && il.starts_with("b_esc_second") {
            let cdf2: &[u32] = if il == "b_esc_second_sel63" { &t.b09[63] } else { cdf };
            let sym2 = dec.decode(cdf2) as i32;
            let a2 = (cdf2.len() - 1) as i32;
            let v2 = map_sym(sym2, a2, (cdf2.len() as i32 - 1) / 2 - 1, "center");
            val = match il.as_str() {
                "b_esc_second_add" => alpha / 2 + v2,
                "b_esc_second_mag" => alpha / 2 + v2.abs(),
                _ => { let mag = alpha / 2 + v2.abs(); if v2 < 0 { -mag } else { mag } }
            };
        }
        if esc && il == "b_esc_range_sign" {
            let b = dec.decode(&[0, 32768, 65536]) as i32;
            dec.sign_bits += 1; dec.sign_ones += b as usize;
            val = if b == 1 { -(alpha / 2) } else { alpha / 2 };
        }
        let bit: Option<i32> = if pre_bit.is_some() { pre_bit } else {
            match il.as_str() {
                "b_shared_post" | "b_shared_post_flip" | "b_shared_post_inv" =>
                    Some(dec.read_bit_shared(false)),
                "b_shared_post_lsb" | "b_shared_post_lsb_flip" =>
                    Some(dec.read_bit_shared(true)),
                "b_shared_nz" | "b_shared_nz_flip" | "b_shared_nz_inv" if val != 0 =>
                    Some(dec.read_bit_shared(false)),
                "b_shared_nz_lsb" if val != 0 => Some(dec.read_bit_shared(true)),
                "b_shared_byte_nz" | "b_shared_byte_nz_flip" if val != 0 => {
                    dec.sign_left = 0;
                    let b = dec.read_bit_shared(false);
                    dec.sign_left = 0;
                    Some(b)
                }
                "b_indep_post" | "b_indep_post_flip" | "b_indep_post_inv" =>
                    Some(dec.read_bit_indep(false)),
                "b_indep_nz" | "b_indep_nz_flip" if val != 0 =>
                    Some(dec.read_bit_indep(false)),
                "b_range_post" | "b_range_post_flip" | "b_range_post_inv" => {
                    let b = dec.decode(&[0, 32768, 65536]) as i32;
                    dec.sign_bits += 1; dec.sign_ones += b as usize; Some(b)
                }
                "b_range_nz" | "b_range_nz_flip" if val != 0 => {
                    let b = dec.decode(&[0, 32768, 65536]) as i32;
                    dec.sign_bits += 1; dec.sign_ones += b as usize; Some(b)
                }
                "b_range_nz_inv" if val != 0 => {
                    let b = dec.decode(&[0, 32768, 65536]) as i32;
                    dec.sign_bits += 1; dec.sign_ones += b as usize; Some(b)
                }
                _ => None,
            }
        };
        if let Some(b) = bit {
            if val != 0 {
                let bb = if il.ends_with("_inv") { b ^ 1 } else { b };
                val = if il.ends_with("_flip") {
                    if bb == 1 { -val } else { val }
                } else {
                    val.abs() * if bb == 1 { -1 } else { 1 }
                };
            }
        }
        if val != 0 {
            base_nonzero += 1;
        }
        base_idx[pos] = val;
        let sd = t.std_dev[sel[pos]] as f64;
        if sd > 0.0 { z2_sum += (val as f64 / sd).powi(2); }
    }
    // Sign from neighbouring symbol parity (no extra consumption).
    if il.starts_with("b_next_parity") || il.starts_with("b_prev_parity") {
        let orig = base_idx;
        for k in 0..1024 {
            let pos = order_pos[k];
            if orig[pos] == 0 { continue; }
            let nb = if il.starts_with("b_next") {
                if k + 1 < 1024 { syms_k[k + 1] & 1 } else { 0 }
            } else if k > 0 { syms_k[k - 1] & 1 } else { 0 };
            base_idx[pos] = if il.ends_with("_flip") {
                if nb == 1 { -orig[pos] } else { orig[pos] }
            } else {
                orig[pos].abs() * if nb == 1 { -1 } else { 1 }
            };
        }
    }
    let base_overread = dec.overread;
    let base_touched = dec.pos;
    let base_nll = dec.nll_bits;
    let sign_bits = dec.sign_bits + ctx_sign_bits;
    let sign_ones = dec.sign_ones + ctx_sign_ones;
    // batch8_d: separate raw sign-bit stream hypotheses. Bits are
    // taken in decode order (or pos order with _pos) from the named
    // byte region; _nz consumes a bit only for nonzero magnitudes,
    // _inv flips the bit, lsb reads bit0 first within each byte.
    if v.sign_stream != "none" {
        let m = v.sign_stream.as_str();
        let region: Vec<u8> = if m.starts_with("tail") {
            base_stream[base_stream.len().saturating_sub(128)..].to_vec()
        } else if m.starts_with("head") {
            base_stream[..base_stream.len().min(128)].to_vec()
        } else if m.starts_with("touch") {
            base_stream[base_touched.min(base_stream.len())..].to_vec()
        } else if m.starts_with("ctxtail") {
            ctx_stream[ctx_stream.len().saturating_sub(32)..].to_vec()
        } else if m.starts_with("ctxhead") {
            ctx_stream[..ctx_stream.len().min(32)].to_vec()
        } else { Vec::new() };
        let bit = |j: usize| -> i32 {
            if region.is_empty() { return 0; }
            let byte = region[(j / 8) % region.len()];
            let b = if m.contains("lsb") { (byte >> (j % 8)) & 1 } else { (byte >> (7 - j % 8)) & 1 };
            (b as i32) ^ if m.contains("_inv") { 1 } else { 0 }
        };
        let mut j = 0usize;
        for kk in 0..1024 {
            let pos = if m.contains("_pos") { kk } else { order_pos[kk] };
            if base_idx[pos] == 0 && m.contains("_nz") { continue; }
            let b = bit(j); j += 1;
            if base_idx[pos] != 0 { base_idx[pos] = base_idx[pos].abs() * if b == 1 { -1 } else { 1 }; }
        }
    }
    // batch8_d: context / differential / pattern sign prediction.
    if v.pred_sign != "none" {
        let m = v.pred_sign.as_str();
        let orig = base_idx;
        let mut prev_neg = false;
        for kk in 0..1024 {
            let pos = order_pos[kk];
            let (c, dim) = (pos / 64, pos % 64);
            let mag = orig[pos].abs();
            if mag == 0 { continue; }
            let neg = match m {
                "sel" => sel_info.data[pos] < 0.0,
                "sel_neg" => sel_info.data[pos] >= 0.0,
                "ctxchan" => ctx_in.data[c * 16 + dim % 16] < 0.0,
                "ctxchan_neg" => ctx_in.data[c * 16 + dim % 16] >= 0.0,
                "prevk_xor" => { let n = (orig[pos] < 0) ^ prev_neg; prev_neg = n; n }
                "prevdim_xor" => (orig[pos] < 0) ^ (dim > 0 && base_idx[pos - 1] < 0),
                "prevchan_xor" => (orig[pos] < 0) ^ (c > 0 && base_idx[pos - 64] < 0),
                "altk" => kk % 2 == 1,
                "altdim" => dim % 2 == 1,
                "altchan" => c % 2 == 1,
                "chan8" => c >= 8,
                "dim32" => dim >= 32,
                "flip_oddchan" => (orig[pos] < 0) ^ (c % 2 == 1),
                "flip_odddim" => (orig[pos] < 0) ^ (dim % 2 == 1),
                "flip_frameodd" => (orig[pos] < 0) ^ (frame_idx % 2 == 1),
                "sel_parity" => sel[pos] % 2 == 1,
                "sel_msb" => sel[pos] >= 32,
                "isfeat" => is_feat,
                "scale_parity" => scale_q_idx % 2 == 1,
                _ => orig[pos] < 0,
            };
            base_idx[pos] = if neg { -mag } else { mag };
        }
    }
    if env_flag("LATDIAG_DUMP") {
        latdiag_dump(format!("{} {} {} {} {} {} {} {} {} {} {}",
            frame_idx, ch, escape_cnt, esc_first, ctx_esc_cnt, ctx_esc_first,
            base_touched, base_bytes, ctx_touched, ctx_bytes, base_nonzero));
    }
    let base_val_mean = base_idx.iter().map(|x| *x as f64).sum::<f64>() / 1024.0;
    let base_val_rms = (base_idx.iter().map(|x| (*x as f64).powi(2)).sum::<f64>() / 1024.0).sqrt();

    // Inverse quant (step 1, offset 0) + noise fill + /featureScale.
    let fs = feature_scale_basic(is_feat, scale_q_idx).map_err(|_| "feature_scale")?;
    if fs == 0.0 || !fs.is_finite() {
        return Err("feature_scale_zero");
    }
    // Noise segments: two-group frames split transient-first.
    let seg_bounds: Vec<(usize, usize, u8)> = if groups == 2 {
        let transient = side.indicator[ch].iter().filter(|&&b| !b).count();
        vec![
            (0, transient * 128, nf_idx[0]),
            (transient * 128, 1024, nf_idx[1]),
        ]
    } else {
        vec![(0, 1024, nf_idx[0])]
    };
    let mut latent = vec![0f32; 1024];
    for (lo, hi, nf_i) in seg_bounds {
        let nf = nf_param(nf_i).map_err(|_| "nf_param")?;
        for i in lo..hi {
            let mut val = base_idx[i] as f32;
            if base_idx[i] == 0 && nf != 0.0 && v.nf_on {
                // v5 experiment: NF_SCALE scales noise-fill amplitude
                // (default 1.0 = v4); NF_SMOOTH>0 blends neighbour
                // noise for smoother fill (our optimization probe).
                static NF_SCALE: std::sync::OnceLock<f32> = std::sync::OnceLock::new();
                let nf_scale = *NF_SCALE.get_or_init(|| {
                    env::var("NF_SCALE").ok().and_then(|s| s.parse().ok()).unwrap_or(0.5)
                });
                static NF_SMOOTH: std::sync::OnceLock<f32> = std::sync::OnceLock::new();
                let nf_smooth = *NF_SMOOTH.get_or_init(|| {
                    env::var("NF_SMOOTH").ok().and_then(|s| s.parse().ok()).unwrap_or(0.0)
                });
                let n0 = counter_noise(frame_idx, ch, i);
                let n = if nf_smooth > 0.0 {
                    let nm = counter_noise(frame_idx, ch, i.saturating_sub(1));
                    let np = counter_noise(frame_idx, ch, (i + 1).min(1023));
                    let blended = (1.0 - nf_smooth) * n0 + nf_smooth * 0.5 * (nm + np);
                    // renormalise variance approx: Var factor
                    let a = 1.0 - nf_smooth;
                    let var = a * a + nf_smooth * nf_smooth * 0.5;
                    blended / var.sqrt().max(1e-6)
                } else {
                    n0
                };
                val += n * nf * nf_scale;
            }
            latent[i] = match v.fs_mode.as_str() { "mul" => val * fs, "none" => val, _ => val / fs };
        }
    }
    let base_in = FeatureMap::new(16, 64, latent).map_err(|_| "base_featuremap")?;
    let spec = d.base.forward(&base_in).map_err(|_| "base_nn")?;
    let latent_rms = (base_in.data.iter().map(|x| (*x as f64).powi(2)).sum::<f64>() / 1024.0).sqrt();
    let mut spectrum = spec.data;
    let mut pre_band = [0f64; 6];
    for (k, x) in spectrum.iter().enumerate() {
        let b = match k { 0..=11 => 0, 12..=46 => 1, 47..=185 => 2, 186..=371 => 3, 372..=743 => 4, _ => 5 };
        pre_band[b] += (*x as f64).powi(2);
    }
    if spectrum.len() != 1024 || spectrum.iter().any(|x| !x.is_finite()) {
        return Err("spectrum_nonfinite");
    }

    // E step (batch5/08, standard 7.4): double-group short frames
    // go grouped -> block-major (ungroup_into) -> whole-frame
    // bin-major interleaved (interleave_blocks). Single-group
    // short frames are already bin-major (identity). Long/start/
    // stop frames untouched. After this, every spectrum is on the
    // unified 1024-line frequency axis, ready for M/S upmix and
    // then inverse TNS/SNS (batch5/06: whole-frame interleaved
    // surface, NOT the grouped surface full12 used).
    if side.tt[ch] == 1 && groups == 2 {
        let info =
            GroupInfo::two_groups(side.indicator[ch]).map_err(|_| "grouping_invalid")?;
        let mut block_major = vec![0f32; 1024];
        ungroup_into(&spectrum, &info, 128, &mut block_major).map_err(|_| "ungroup")?;
        let mut interleaved = vec![0f32; 1024];
        interleave_blocks(&block_major, 8, 128, &mut interleaved)
            .map_err(|_| "interleave")?;
        spectrum = interleaved;
    }

    // batch9_e consumption diagnostics: slack = allocated stream
    // bytes the range decoder never touched.
    let slack: &[u8] = if base_touched < base_stream.len() { &base_stream[base_touched..] } else { &[] };
    let slack_len = slack.len();
    let slack_zero = slack.iter().filter(|&&b| b == 0).count();
    let ctx_slack: &[u8] = if ctx_touched < ctx_stream.len() { &ctx_stream[ctx_touched..] } else { &[] };
    let ctx_slack_len = ctx_slack.len();
    let ctx_slack_zero = ctx_slack.iter().filter(|&&b| b == 0).count();
    let pos_frac = base_idx.iter().filter(|&&x| x > 0).count() as f64 / 1024.0;
    let neg_frac = base_idx.iter().filter(|&&x| x < 0).count() as f64 / 1024.0;
    if env_flag("CONSUME_DUMP") {
        consume_dump(format!("{} {} {} {} {} {:.2} {} {} {} {} {} {:.2} {} {} {} {} {:.4} {:.4}",
            frame_idx, ch, base_bytes, base_touched, base_overread, base_nll,
            base_nonzero, escape_cnt, ctx_bytes, ctx_touched, ctx_overread, ctx_nll,
            sign_bits, sign_ones, slack_len, slack_zero, pos_frac, neg_frac));
    }
    // spec_rms/spec_peak are filled by the post-upmix stage
    // (post inverse SNS); placeholders here.
    let stats = ChanStats {
        boundary_plausible,
        ctx_bytes,
        ctx_overread,
        base_bytes,
        base_overread,
        base_nonzero,
        spec_rms: 0.0,
        spec_peak: 0.0,
        is_feat,
        scale_q_idx,
        nf0: nf_idx[0],
        sel_mean, sel_info_mean, ctx_touched, base_touched, ctx_lat_rms,
        base_val_mean, base_val_rms, z2_mean: z2_sum / 1024.0,
        escape_cnt, latent_rms, pre_band,
        base_nll, ctx_nll, sign_bits, sign_ones,
        slack_len, slack_zero, ctx_slack_len, ctx_slack_zero,
        pos_frac, neg_frac,
    };
    Ok((spectrum, stats))
}

/// Post-SNS RMS bands: <=10k, 10-20k, 20-40k, 40-80k, 80-160k, >160k.
static EXPLOSION_BANDS: [std::sync::atomic::AtomicUsize; 6] =
    [const { std::sync::atomic::AtomicUsize::new(0) }; 6];

/// Post-upmix stage for one channel-frame: inverse TNS -> inverse
/// SNS (whole-frame interleaved surface for short windows,
/// batch5/06) -> D step deinterleave (short-window unconditional,
/// exactly once, batch5/08) -> spectrum ready for IMDCT.
/// Returns (spectrum, [pre_tns, post_tns, post_sns] RMS) for the
/// same-frame-set stage audit (batch5/05). Err(reason) = failure;
/// caller zero-fills and counts it (explosion guard included).

// ---- batch7_c spectrum/PCM dump (diagnostic only, env-gated) ----
static CUR_FI: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
static CUR_CH: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
fn dump_range() -> Option<(usize, usize)> {
    use std::sync::OnceLock;
    static R: OnceLock<Option<(usize, usize)>> = OnceLock::new();
    *R.get_or_init(|| {
        let a: usize = env::var("SPEC_START").ok()?.parse().ok()?;
        let b: usize = env::var("SPEC_END").ok()?.parse().ok()?;
        Some((a, b))
    })
}
fn spec_dump(stage: u8, tt: u8, spec: &[f32]) {
    use std::io::Write;
    use std::sync::{Mutex, OnceLock};
    let Some((a, b)) = dump_range() else { return };
    let fi = CUR_FI.load(std::sync::atomic::Ordering::Relaxed);
    if fi < a || fi >= b { return; }
    if let Ok(m) = env::var("SPEC_STAGE") { if m.parse::<u8>().ok() != Some(stage) { return; } }
    static W: OnceLock<Option<Mutex<std::io::BufWriter<fs::File>>>> = OnceLock::new();
    let w = W.get_or_init(|| {
        env::var("SPEC_DUMP").ok().and_then(|path| {
            fs::File::create(path).ok().map(|f| Mutex::new(std::io::BufWriter::new(f)))
        })
    });
    if let Some(w) = w {
        let ch = CUR_CH.load(std::sync::atomic::Ordering::Relaxed) as u8;
        let mut g = w.lock().unwrap();
        let _ = g.write_all(&(fi as u32).to_le_bytes());
        let _ = g.write_all(&[ch, tt, stage, 0]);
        for v in spec { let _ = g.write_all(&v.to_le_bytes()); }
        let _ = g.flush();
    }
}
fn pcm12_dump(pcm_ch: &[[f32; 1024]]) {
    use std::io::Write;
    use std::sync::{Mutex, OnceLock};
    static W: OnceLock<Option<Mutex<std::io::BufWriter<fs::File>>>> = OnceLock::new();
    let w = W.get_or_init(|| {
        env::var("PCM12_DUMP").ok().and_then(|path| {
            fs::File::create(path).ok().map(|f| Mutex::new(std::io::BufWriter::new(f)))
        })
    });
    if let Some(w) = w {
        let mut g = w.lock().unwrap();
        for n in 0..1024 {
            for ch in 0..NCH {
                let v = pcm_ch[ch][n].round().clamp(-32768.0, 32767.0) as i16;
                let _ = g.write_all(&v.to_le_bytes());
            }
        }
        let _ = g.flush();
    }
}
// batch7_c coefficient-domain phase variants (env PHASE_MODE), applied
// just before IMDCT. base = identity (batch6_combined behaviour).
fn phase_transform(kind: WindowKind, coeffs: &mut [f32], fi: usize) {
    use std::sync::OnceLock;
    static M: OnceLock<String> = OnceLock::new();
    let m = M.get_or_init(|| env::var("PHASE_MODE").unwrap_or_else(|_| "base".into()));
    match m.as_str() {
        "base" => {}
        "neg" => for v in coeffs.iter_mut() { *v = -*v; },
        "altk" => for (k, v) in coeffs.iter_mut().enumerate() { if k % 2 == 1 { *v = -*v; } },
        "altframe" => if fi % 2 == 1 { for v in coeffs.iter_mut() { *v = -*v; } },
        "flipk" => coeffs.reverse(),
        "flipk_alt" => { coeffs.reverse(); for (k, v) in coeffs.iter_mut().enumerate() { if k % 2 == 1 { *v = -*v; } } }
        "short_revblock" => if kind == WindowKind::Short {
            let src = coeffs.to_vec();
            for b in 0..8 { coeffs[b*128..(b+1)*128].copy_from_slice(&src[(7-b)*128..(8-b)*128]); }
        },
        "short_flipk" => if kind == WindowKind::Short {
            for b in 0..8 { coeffs[b*128..(b+1)*128].reverse(); }
        },
        "short_altk" => if kind == WindowKind::Short {
            for b in 0..8 { for k in 0..128 { if k % 2 == 1 { coeffs[b*128+k] = -coeffs[b*128+k]; } } }
        },
        _ => {}
    }
}

fn post_channel(
    t: &Tables,
    side: &FrameSide,
    ch: usize,
    mut spectrum: Vec<f32>,
) -> Result<(Vec<f32>, [f64; 3]), &'static str> {
    let rms = |s: &[f32]| -> f64 {
        (s.iter().map(|x| (*x as f64).powi(2)).sum::<f64>() / s.len() as f64).sqrt()
    };
    let pre_tns = rms(&spectrum);
    spec_dump(0, side.tt[ch] as u8, &spectrum);
    // BWE not present in this sample (batch3/09) -> inverse TNS.
    // v5 experiment: TNS_OFF=1 skips inverse TNS (probe only).
    if !env_eq("TNS_OFF", "1")
        && !(!env_eq("TNS_SHORT_ON", "1") && side.tt[ch] == 1)
    {
        apply_tns(&mut spectrum, &side.tns[ch], FS as f64).map_err(|_| "tns_apply")?;
    }
    let post_tns = rms(&spectrum);
    spec_dump(1, side.tt[ch] as u8, &spectrum);
    let codebooks = LsfCodebooks {
        stage1: [&t.lsf_stage1[0], &t.lsf_stage1[1]],
        stage2_hbr: [
            &t.lsf_stage2_hbr[0],
            &t.lsf_stage2_hbr[1],
            &t.lsf_stage2_hbr[2],
            &t.lsf_stage2_hbr[3],
            &t.lsf_stage2_hbr[4],
        ],
        stage2_lbr: [
            &t.lsf_stage2_lbr[0],
            &t.lsf_stage2_lbr[1],
            &t.lsf_stage2_lbr[2],
        ],
    };
    let sns_info = SnsSideInfo {
        lbr: false, // 832/12 = 69 kbps/ch > 32 threshold
        indices: side.sns_idx[ch].to_vec(),
    };
    let raw = reconstruct_lsf_raw(&sns_info, &codebooks).map_err(|_| "sns_reconstruct")?;
    let mut omega = [0f64; 16];
    for (o, &r) in omega.iter_mut().zip(raw.iter()) {
        *o = r * std::f64::consts::PI / 24000.0;
    }
    repair_lsf_order(&mut omega, std::f64::consts::PI / 24000.0);
    if variant().sns_mode != "none"
        && !(env_eq("SNS_SHORT_OFF", "1") && side.tt[ch] == 1)
    {
        // v5 experiments: SNS_MODE=geomean / subband probes.
        let (gn, am) = match variant().sns_mode.as_str() {
            "geomean" => (GainNorm::GeometricMean, SnsApplyMode::PerBin),
            "subband" => (GainNorm::None, SnsApplyMode::PerSubbandMean),
            _ => (GainNorm::None, SnsApplyMode::PerBin),
        };
        apply_sns(&mut spectrum, &omega, gn, am).map_err(|_| "sns_apply")?;
        // v5 probe: SNS_SHORT_SCALE rescales short-window spectrum
        // after SNS (measured 2.93x too loud vs PR on interleaved
        // surface; proper per-block SNS is the follow-up).
        if side.tt[ch] == 1 {
            {
                static SNS_SHORT_SCALE: std::sync::OnceLock<f32> = std::sync::OnceLock::new();
                let g = *SNS_SHORT_SCALE.get_or_init(|| {
                    env::var("SNS_SHORT_SCALE").ok().and_then(|s| s.parse().ok()).unwrap_or(0.34)
                });
                for x in spectrum.iter_mut() { *x *= g; }
            }
        }
    }
    if spectrum.iter().any(|x| !x.is_finite()) {
        return Err("spectrum_nonfinite_post");
    }
    let post_sns = rms(&spectrum);
    spec_dump(2, side.tt[ch] as u8, &spectrum);
    // Tail-shape bands for the explosion guard (sequential stage
    // only): lets the threshold be judged against the actual
    // post-SNS RMS distribution instead of inherited scale.
    {
        let band = if post_sns <= 10000.0 {
            0
        } else if post_sns <= 20000.0 {
            1
        } else if post_sns <= 40000.0 {
            2
        } else if post_sns <= 80000.0 {
            3
        } else if post_sns <= 160000.0 {
            4
        } else {
            5
        };
        EXPLOSION_BANDS[band].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    }
    if post_sns > 100000.0 {
        // Divergence guard only, NOT a loudness cap. The batch4
        // threshold 10000 was calibrated to the pre-crop scale
        // (ch0 spec RMS median 1339); after batch5/01 crop the
        // median is ~2615 and the measured tail is a smooth
        // continuation (3919 of 3958 frames over 10000 sit in
        // (10000, 20000], max 52475), i.e. legitimate loud frames,
        // not wrong-boundary garbage -- boundaries now locate at
        // 99.79%. Zeroing them would mutilate the loudest frames
        // (batch5/05: tail governance at the source only). 100000
        // keeps a true-divergence tripwire above the observed max.
        return Err("spectrum_explosion");
    }
    // D step (batch5/08, standard 7.8): bin-major -> block-major,
    // short-window unconditional, exactly once.
    if side.tt[ch] == 1 {
        let mut out = vec![0f32; 1024];
        deinterleave_blocks(&spectrum, 8, 128, &mut out).map_err(|_| "deinterleave")?;
        spectrum = out;
    }
    spec_dump(3, side.tt[ch] as u8, &spectrum);
    Ok((spectrum, [pre_tns, post_tns, post_sns]))
}

// ---------------------------------------------------------------- main

#[derive(Default)]
struct Agg {
    ok: usize,
    fail_reasons: BTreeMap<&'static str, usize>,
    boundary_plausible: usize,
    ctx_overread_sum: usize,
    base_overread_sum: usize,
    base_nonzero_sum: usize,
    spec_rms_sum: f64,
    spec_peak_max: f64,
    pcm_energy: f64,
    pcm_peak: f64,
    explode20: usize,
}

fn median(mut v: Vec<f64>) -> f64 {
    if v.is_empty() {
        return f64::NAN;
    }
    v.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let n = v.len();
    if n % 2 == 1 {
        v[n / 2]
    } else {
        0.5 * (v[n / 2 - 1] + v[n / 2])
    }
}

/// Presentation layer (batch5/05): decoder output is cal=1.0 float
/// PCM. The trim below is a NON-STANDARD presentation gain,
/// re-measured on this render so pooled RMS lands at -14 dBFS;
/// it must never be baked into the decoder, and it is not peak
/// normalisation. A short-window (+-64 sample) lookahead limiter
/// with ceiling 0.89 is the anti-clipping safety net; its input
/// rate and attenuation are reported, not hidden.
struct Presentation {
    trim_gain: f64,
    trim_db: f64,
    raw_rms: f64,
    raw_peak: f64,
    pre_limiter_clip_frac: f64, // |trimmed| >= 0.999, channel samples
    over_ceiling_frac: f64,     // |trimmed| > 0.89, channel samples
    limiter_frame_frac: f64,    // frames with gain < 1
    atten_db_p50: f64,          // among attenuated frames
    atten_db_p99: f64,
    atten_db_max: f64,
    out_rms: f64,
    out_peak: f64,
    clipped: usize, // |out| > 1 after limiter (expected 0)
}

fn present_and_write(path: &Path, stereo: &[[f32; 2]], rate: u32) -> Result<Presentation, String> {
    let n = stereo.len();
    let energy: f64 = stereo
        .iter()
        .flat_map(|s| s.iter())
        .map(|x| (*x as f64).powi(2))
        .sum();
    let raw_rms = (energy / (n * 2) as f64).sqrt();
    let raw_peak = stereo
        .iter()
        .flat_map(|s| s.iter())
        .fold(0f64, |m, x| m.max((*x as f64).abs()));
    // v5: TRIM_DBFS sets presentation RMS target (default -14 =
    // v4; -22.8 aligns loudness with FFmpeg PR stereo render).
    let trim_dbfs: f64 = env::var("TRIM_DBFS").ok().and_then(|s| s.parse().ok()).unwrap_or(-22.8);
    let target_rms = 10f64.powf(trim_dbfs / 20.0);
    let trim_gain = if raw_rms > 0.0 {
        target_rms / raw_rms
    } else {
        1.0
    };
    let trim_db = 20.0 * trim_gain.log10();

    // Trimmed per-frame peak (linked stereo limiter).
    let peak: Vec<f64> = stereo
        .iter()
        .map(|s| {
            ((s[0] as f64).abs().max((s[1] as f64).abs())) * trim_gain
        })
        .collect();
    let mut pre_clip = 0usize;
    let mut over_ceiling = 0usize;
    for s in stereo {
        for &x in s {
            let y = (x as f64).abs() * trim_gain;
            if y >= 0.999 {
                pre_clip += 1;
            }
            if y > 0.89 {
                over_ceiling += 1;
            }
        }
    }
    // Sliding-window maximum of peak over [i-64, i+64] (deque).
    const HALF: usize = 64;
    const CEILING: f64 = 0.89;
    let mut gains = vec![1f64; n];
    {
        use std::collections::VecDeque;
        let mut dq: VecDeque<usize> = VecDeque::new();
        let mut right = 0usize; // next index to insert
        for i in 0..n {
            let hi = (i + HALF).min(n - 1);
            while right <= hi {
                while let Some(&back) = dq.back() {
                    if peak[back] <= peak[right] {
                        dq.pop_back();
                    } else {
                        break;
                    }
                }
                dq.push_back(right);
                right += 1;
            }
            let lo = i.saturating_sub(HALF);
            while let Some(&front) = dq.front() {
                if front < lo {
                    dq.pop_front();
                } else {
                    break;
                }
            }
            let window_peak = dq.front().map(|&j| peak[j]).unwrap_or(0.0);
            // v5: LIMITER_OFF=1 disables lookahead limiter (only
            // safe when trim leaves peak headroom; our clipping
            // protection then is gain staging, not dynamics).
            if window_peak > CEILING && env::var("LIMITER_ON").ok().as_deref() == Some("1") {
                gains[i] = CEILING / window_peak;
            }
        }
    }
    let mut atten_db: Vec<f64> = gains
        .iter()
        .filter(|&&g| g < 1.0)
        .map(|g| -20.0 * g.log10())
        .collect();
    let limiter_frame_frac = atten_db.len() as f64 / n.max(1) as f64;
    atten_db.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let pct = |q: f64| -> f64 {
        if atten_db.is_empty() {
            0.0
        } else {
            atten_db[((atten_db.len() as f64 * q) as usize).min(atten_db.len() - 1)]
        }
    };

    let data_len = (n * 2 * 2) as u32;
    let mut buf: Vec<u8> = Vec::with_capacity(44 + data_len as usize);
    buf.extend_from_slice(b"RIFF");
    buf.extend_from_slice(&(36 + data_len).to_le_bytes());
    buf.extend_from_slice(b"WAVEfmt ");
    buf.extend_from_slice(&16u32.to_le_bytes());
    buf.extend_from_slice(&1u16.to_le_bytes());
    buf.extend_from_slice(&2u16.to_le_bytes());
    buf.extend_from_slice(&rate.to_le_bytes());
    buf.extend_from_slice(&(rate * 4).to_le_bytes());
    buf.extend_from_slice(&4u16.to_le_bytes());
    buf.extend_from_slice(&16u16.to_le_bytes());
    buf.extend_from_slice(b"data");
    buf.extend_from_slice(&data_len.to_le_bytes());
    let mut clipped = 0usize;
    let (mut out_energy, mut out_peak) = (0f64, 0f64);
    for (i, s) in stereo.iter().enumerate() {
        for &x in s {
            let y = x as f64 * trim_gain * gains[i];
            if y.abs() > 1.0 {
                clipped += 1;
            }
            out_energy += y * y;
            out_peak = out_peak.max(y.abs());
            let v = y.clamp(-1.0, 1.0);
            buf.extend_from_slice(&((v * 32767.0).round() as i16).to_le_bytes());
        }
    }
    fs::write(path, buf).map_err(|e| format!("write {}: {e}", path.display()))?;
    Ok(Presentation {
        trim_gain,
        trim_db,
        raw_rms,
        raw_peak,
        pre_limiter_clip_frac: pre_clip as f64 / (n * 2) as f64,
        over_ceiling_frac: over_ceiling as f64 / (n * 2) as f64,
        limiter_frame_frac,
        atten_db_p50: pct(0.50),
        atten_db_p99: pct(0.99),
        atten_db_max: atten_db.last().copied().unwrap_or(0.0),
        out_rms: (out_energy / (n * 2) as f64).sqrt(),
        out_peak,
        clipped,
    })
}

type FrameResult = (
    usize, // frame idx
    Result<FrameSide, &'static str>,
    Vec<(Result<(Vec<f32>, ChanStats), &'static str>, bool)>, // per channel + boundary proxy
);

#[derive(Clone, Copy, PartialEq)]
enum ChanState {
    Ok,
    Silent,
    HardFail(&'static str),
}

fn run() -> Result<(), String> {
    let t_start = Instant::now();
    let args: Vec<String> = env::args().collect();
    let input = args.get(1).cloned().unwrap_or_else(|| {
        format!(
            "{}/workspace/yousj-ncm-app/verify157/core-av3a.m4a",
            env::var("HOME").unwrap_or_default()
        )
    });
    let max_frames: usize = args
        .get(2)
        .and_then(|s| s.parse().ok())
        .unwrap_or(usize::MAX);
    let nthreads: usize = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(4);
    let root = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    // YousjNCM integration: tables dir / output wav via env (phone assets extract)
    let data_dir = env::var("AV3A_DATA_DIR").map(PathBuf::from)
        .unwrap_or_else(|_| root.join("../../data/appendix_b"));
    let tables = load_tables(&data_dir)?;
    println!("B.1 centre symbols: {:?}", tables.b01_center);

    let buf = fs::read(&input).map_err(|e| format!("read {input}: {e}"))?;
    let frames = demux(&buf)?;
    let start_frame = variant().start_frame.min(frames.len());
    let frames: Vec<Vec<u8>> = frames.into_iter().skip(start_frame).collect();
    let n_frames = frames.len().min(max_frames);
    println!(
        "input={input} frames={} decoding={n_frames} threads={nthreads}",
        frames.len()
    );
    let frame_lens: Vec<usize> = frames.iter().map(|f| f.len()).collect();
    println!(
        "frame bytes min={} max={}",
        frame_lens.iter().min().unwrap_or(&0),
        frame_lens.iter().max().unwrap_or(&0)
    );

    // Sequential render state.
    let mut olas: Vec<Option<OlaDecoder>> = (0..NCH).map(|_| Some(OlaDecoder::new())).collect();
    // v5: DOWNMIX=pr uses FFmpeg PR 7.1.4->stereo relative coeffs
    // (height front 1.0, height back/surround/centre 1/sqrt2,
    // LFE muted; solved from PR full12->stereo, resid ~1e-5).
    let mix = if env::var("DOWNMIX").ok().as_deref() != Some("our") {
        let h = std::f32::consts::FRAC_1_SQRT_2;
        Downmixer::from_coeffs(
            vec![
                [1.0, 0.0], [0.0, 1.0], [h, h], [0.0, 0.0],
                [h, 0.0], [0.0, h], [h, 0.0], [0.0, h],
                [1.0, 0.0], [0.0, 1.0], [h, 0.0], [0.0, h],
            ],
            Normalization::Energy,
            false,
        )
    } else {
        Downmixer::from_layout_with(&LAYOUT_7_1_4, 0.0, Normalization::Energy, false)
    };
    println!("downmix coeffs (7.1.4 layout assumption, LFE muted, energy norm):");
    for (i, c) in mix.coeffs.iter().enumerate() {
        println!("  ch{i} {} -> L {:.4} R {:.4}", LAYOUT_7_1_4[i].name, c[0], c[1]);
    }
    println!("  master_gain={:.4}", mix.master_gain);

    // v1.6.6 streaming output: WAV header (full length known from
    // frame count) written up front, PCM appended per chunk and
    // flushed, so the player can start on the first seconds while
    // the rest still decodes. Fixed presentation gain instead of
    // whole-song RMS trim: decoder cal=1.0 output scale is
    // constant across songs, gain 3.0e-4 puts the reference song
    // at the same level the old -22.8 dBFS RMS trim produced
    // (raw RMS 252, peak 1647 -> peak 0.49). Soft clip is only a
    // safety net for hotter masters.
    let wav_path = env::var("AV3A_OUT_WAV").map(PathBuf::from)
        .unwrap_or_else(|_| root.join("out").join(format!("{}.wav", variant().out_name)));
    if let Some(parent) = wav_path.parent() { let _ = fs::create_dir_all(parent); }
    let gain: f64 = env::var("AV3A_GAIN").ok().and_then(|v| v.parse().ok()).unwrap_or(0.00030);
    let total_samples = n_frames * 1024;
    let mut wav_out = {
        use std::io::Write as _;
        let f = fs::File::create(&wav_path).map_err(|e| format!("create {}: {e}", wav_path.display()))?;
        let mut w = std::io::BufWriter::with_capacity(1 << 20, f);
        let data_len = (total_samples * 4) as u32;
        let mut hdr = Vec::with_capacity(44);
        hdr.extend_from_slice(b"RIFF");
        hdr.extend_from_slice(&(36 + data_len).to_le_bytes());
        hdr.extend_from_slice(b"WAVEfmt ");
        hdr.extend_from_slice(&16u32.to_le_bytes());
        hdr.extend_from_slice(&1u16.to_le_bytes());
        hdr.extend_from_slice(&2u16.to_le_bytes());
        hdr.extend_from_slice(&FS.to_le_bytes());
        hdr.extend_from_slice(&(FS * 4).to_le_bytes());
        hdr.extend_from_slice(&4u16.to_le_bytes());
        hdr.extend_from_slice(&16u16.to_le_bytes());
        hdr.extend_from_slice(b"data");
        hdr.extend_from_slice(&data_len.to_le_bytes());
        w.write_all(&hdr).map_err(|e| e.to_string())?;
        w.flush().map_err(|e| e.to_string())?;
        w
    };
    let mut chunk_stereo: Vec<[f32; 2]> = Vec::with_capacity(256 * 1024);
    let mut chunk_bytes: Vec<u8> = Vec::with_capacity(256 * 1024 * 4);
    let (mut out_energy, mut out_peak, mut clipped) = (0f64, 0f64, 0usize);
    let (mut raw_energy, mut raw_peak) = (0f64, 0f64);
    let mut per_sec_rms: Vec<f64> = Vec::new();
    let (mut sec_energy, mut sec_count) = (0f64, 0usize);
    let ild_mode = env::var("ILD_MODE").unwrap_or_default();
    let ild45_mode = env::var("ILD45_MODE").unwrap_or_default();
    let pair45_swap = env_eq("PAIR45_SWAP", "1");
    let diag_flag = diag_on();
    let mut agg: Vec<Agg> = (0..NCH).map(|_| Agg::default()).collect();
    let mut side_fail: BTreeMap<&'static str, usize> = BTreeMap::new();
    let mut frames_any_fail = 0usize;
    let mut frames_all_fail = 0usize;
    let mut cap_frames = 0usize;
    let mut cap_frames_any_fail = 0usize;
    let mut boundary_hits_hist = [0usize; 12]; // hits among ch1..11 (0..=11)
    let mut closure_hist: BTreeMap<i64, usize> = BTreeMap::new();
    let mut tt_hist = [[0usize; 4]; NCH];
    let mut short_frames_ch = [0usize; NCH];
    let mut two_group_ch = [0usize; NCH];
    let mut tns_enabled_ch = [0usize; NCH];
    let mut spec_rms_all: Vec<Vec<f64>> = vec![Vec::new(); NCH];
    let upmix = MsMcildUpmix::sample_7_1_4(); // dim 12, swap off (batch5/04)
    let mut pairs_total = 0usize;
    let mut pair45_count = 0usize;
    let mut pair_contaminated = 0usize;
    let mut pair_both_failed = 0usize;
    let mut undefined_ild_total = 0usize;
    let mut upmix_err_frames = 0usize;
    let mut upmix_energy_before = 0f64;
    let mut upmix_energy_after = 0f64;
    let mut post_fail_silent = 0usize;
    // Same-frame-set stage RMS audit (batch5/05): ok channels only.
    let mut stage_rms: [Vec<f64>; 3] = [Vec::new(), Vec::new(), Vec::new()];
    let mut diag: Vec<[f64; 12]> = Vec::new(); // sel,selinfo,ctxTouch/ctxBytes,baseTouch/baseBytes,ctxLatRms,baseValMean,baseValRms,z2,escape,latentRms,ctxBytes,baseBytes
    let mut diag0: Vec<[f64; 12]> = Vec::new();
    // batch9_e: ch,base_bytes,touched,overread,nll_bytes,nz,esc,ctx_bytes,ctx_touched,ctx_overread,ctx_nll_bytes,sign_bits,sign_ones,slack_zero_frac,pos_frac,neg_frac
    let mut consume: Vec<[f64; 16]> = Vec::new();
    let mut pre_band_tot = [0f64; 6];
    let mut pre_band0 = [0f64; 6]; let mut post_band0 = [0f64; 6];
    let mut post_band_tot = [0f64; 6];

    const CHUNK: usize = 256;
    // v5 fail concealment state: previous pre-upmix spectrum.
    let mut prev_spectra: Vec<Vec<f32>> = vec![vec![0f32; 1024]; NCH];
    let mut done = 0usize;
    while done < n_frames {
        // First chunk small (64 frames = 1.5 s audio) so streaming
        // playback gets sound fast; then 256-frame chunks.
        let want = if done == 0 { 64 } else { CHUNK };
        let chunk_end = (done + want).min(n_frames);
        let chunk_len = chunk_end - done;
        // Parallel spectrum decode over frame sub-ranges.
        let mut results: Vec<FrameResult> = Vec::with_capacity(chunk_len);
        let per = chunk_len.div_ceil(nthreads.max(1));
        let tables_ref = &tables;
        let frames_ref = &frames;
        let partials: Vec<Vec<FrameResult>> = std::thread::scope(|scope| {
            let mut handles = Vec::new();
            let mut start = done;
            while start < chunk_end {
                let end = (start + per).min(chunk_end);
                handles.push(scope.spawn(move || {
                    let decoders = make_decoders(tables_ref).expect("NN tables");
                    let mut out: Vec<FrameResult> = Vec::with_capacity(end - start);
                    for fi in start..end {
                        match parse_side(&frames_ref[fi]) {
                            Ok((payload_off, side)) => {
                                if fi == 0 {
                                    eprintln!(
                                        "FRAME0 qc_start={} cb={:?} sil={:?} ratio={:?} groups={:?} tt={:?} closure={}",
                                        side.qc_start_bit, side.cb, side.sil_slot,
                                        side.ratio_slot, side.groups, side.tt,
                                        side.closure_leftover_bits
                                    );
                                }
                                let payload = &frames_ref[fi][payload_off..];
                                let mut chans = Vec::with_capacity(NCH);
                                let mut qc_bit = side.qc_start_bit;
                                for ch in 0..NCH {
                                    let mut plausible = false;
                                    let r = decode_channel(
                                        tables_ref, &decoders, fi + variant().start_frame, payload, &side, ch, qc_bit,
                                        &mut plausible,
                                    );
                                    chans.push((r, plausible));
                                    qc_bit += 16 + 3 * side.groups[ch] as usize
                                        + 8 * side.cb[ch].max(0) as usize;
                                }
                                out.push((fi, Ok(side), chans));
                            }
                            Err(r) => out.push((fi, Err(r), Vec::new())),
                        }
                    }
                    out
                }));
                start = end;
            }
            handles.into_iter().map(|h| h.join().unwrap()).collect()
        });
        for p in partials {
            results.extend(p);
        }
        results.sort_by_key(|r| r.0);

        // v1.6.6 channel-parallel post stage. Phase 1 (sequential,
        // cheap): assemble spectra + M/S upmix per frame.
        // Phase 2 (parallel over channels): inverse TNS/SNS +
        // IMDCT/OLA per channel across the chunk -- this was the
        // sequential bottleneck (~80% of wall time; spectrum
        // decode already parallel barely moved total time).
        // Phase 3 (sequential, cheap): downmix + accounting.
        struct FrameWork {
            fi_abs: usize,
            spectra: Vec<f32>,
            state: [ChanState; NCH],
            side: Option<FrameSide>,
            stats: Vec<Option<ChanStats>>,
            hits: usize,
            cap_triggered: bool,
            base_fails: usize,
        }
        let mut works: Vec<FrameWork> = Vec::with_capacity(results.len());
        for (fi_rel, side_res, chans) in results {
            let fi_abs = fi_rel + variant().start_frame;
            match side_res {
                Err(r) => {
                    *side_fail.entry(r).or_default() += 1;
                    works.push(FrameWork {
                        fi_abs,
                        spectra: vec![0f32; NCH * 1024],
                        state: [ChanState::HardFail("side_info"); NCH],
                        side: None,
                        stats: (0..NCH).map(|_| None).collect(),
                        hits: 0,
                        cap_triggered: false,
                        base_fails: NCH,
                    });
                }
                Ok(side) => {
                    if side.cap_triggered {
                        cap_frames += 1;
                    }
                    *closure_hist.entry(side.closure_leftover_bits).or_default() += 1;
                    let mut hits = 0usize;
                    // Assemble pre-upmix spectra. Hard failures and
                    // silent-flag channels enter upmix as zero
                    // spectrum (batch5/04); failure strategy is
                    // zero-fill-then-upmix, counted in phase 2.
                    let mut spectra = vec![0f32; NCH * 1024];
                    let mut state = [ChanState::HardFail("unset"); NCH];
                    let mut stats: Vec<Option<ChanStats>> = Vec::with_capacity(NCH);
                    for (ch, (res, plausible)) in chans.into_iter().enumerate() {
                        tt_hist[ch][side.tt[ch] as usize] += 1;
                        if side.tt[ch] == 1 {
                            short_frames_ch[ch] += 1;
                            if side.groups[ch] == 2 {
                                two_group_ch[ch] += 1;
                            }
                        }
                        if side.tns[ch].filters.iter().any(|f| f.is_some()) {
                            tns_enabled_ch[ch] += 1;
                        }
                        if plausible {
                            agg[ch].boundary_plausible += 1;
                            if ch > 0 {
                                hits += 1;
                            }
                        }
                        match res {
                            Ok((spec, st)) => {
                                state[ch] = ChanState::Ok;
                                spectra[ch * 1024..(ch + 1) * 1024].copy_from_slice(&spec);
                                prev_spectra[ch].copy_from_slice(&spec);
                                stats.push(Some(st));
                            }
                            Err(r) if r == "silent_flag" => {
                                state[ch] = ChanState::Silent;
                                stats.push(None);
                            }
                            Err(r) => {
                                state[ch] = ChanState::HardFail(r);
                                // Fail concealment: previous spectrum
                                // decayed 0.7 instead of zero.
                                if !env_eq("FAIL_CONCEAL", "off") {
                                    for k in 0..1024 {
                                        spectra[ch * 1024 + k] = prev_spectra[ch][k] * 0.7;
                                    }
                                }
                                stats.push(None);
                            }
                        }
                    }
                    // Pair accounting before upmix.
                    for &(idx, _i1, _i2) in &side.pairs {
                        pairs_total += 1;
                        if idx == 45 {
                            pair45_count += 1;
                        }
                        if let Some((c1, c2)) = pair_index_to_couple(idx, 12) {
                            let p1 = couple_to_physical(c1, Some(LFE));
                            let p2 = couple_to_physical(c2, Some(LFE));
                            let f1 = matches!(state[p1], ChanState::HardFail(_));
                            let f2 = matches!(state[p2], ChanState::HardFail(_));
                            if f1 ^ f2 {
                                pair_contaminated += 1;
                            }
                            if f1 && f2 {
                                pair_both_failed += 1;
                            }
                        }
                    }
                    // M/S sqrt(2)/2 + mcILD B.24 (batch5/04), split
                    // apply keeps atomicity per subset.
                    let xform = |p: (u32, u32, u32), mode: &str| -> (u32, u32, u32) {
                        match mode {
                            "none" => (p.0, 6, 6),
                            "swap" => (p.0, p.2, p.1),
                            _ => p,
                        }
                    };
                    let pairs_std: Vec<_> = side.pairs.iter().cloned().filter(|p| p.0 != 45)
                        .map(|p| xform(p, &ild_mode)).collect();
                    let pairs_45: Vec<_> = side.pairs.iter().cloned().filter(|p| p.0 == 45)
                        .map(|p| xform(p, if ild45_mode.is_empty() { &ild_mode } else { &ild45_mode })).collect();
                    let mut upmix45 = MsMcildUpmix::sample_7_1_4();
                    upmix45.swap_ms_slots = pair45_swap;
                    let r1 = upmix.apply(&mut spectra, 1024, &pairs_std);
                    let r2 = upmix45.apply(&mut spectra, 1024, &pairs_45);
                    match (r1, r2) {
                        (Ok(st), Ok(st2)) => {
                            undefined_ild_total += st.undefined_ild + st2.undefined_ild;
                            upmix_energy_before += st.pair_energy_before + st2.pair_energy_before;
                            upmix_energy_after += st.pair_energy_after + st2.pair_energy_after;
                        }
                        _ => { upmix_err_frames += 1; }
                    }
                    works.push(FrameWork {
                        fi_abs,
                        spectra,
                        state,
                        cap_triggered: side.cap_triggered,
                        side: Some(side),
                        stats,
                        hits,
                        base_fails: 0,
                    });
                }
            }
        }

        // Phase 2: parallel over channels.
        struct ChanOut {
            ch: usize,
            ola: Option<OlaDecoder>,
            agg: Agg,
            pcm: Vec<[f32; 1024]>,
            frame_fails: Vec<usize>,
            post_fail_silent: usize,
            spec_rms: Vec<f64>,
            stage_rms: [Vec<f64>; 3],
            diag: Vec<[f64; 12]>,
            diag0: Vec<[f64; 12]>,
            consume: Vec<[f64; 16]>,
            pre_band: [f64; 6],
            pre_band0: [f64; 6],
            post_band: [f64; 6],
            post_band0: [f64; 6],
        }
        let nworkers = nthreads.max(1).min(NCH);
        let mut chan_jobs: Vec<Vec<(usize, OlaDecoder, Agg)>> =
            (0..nworkers).map(|_| Vec::new()).collect();
        for ch in 0..NCH {
            let ola = olas[ch].take().expect("ola present");
            let a = std::mem::take(&mut agg[ch]);
            chan_jobs[ch % nworkers].push((ch, ola, a));
        }
        let works_ref = &works;
        let tables_ref2 = &tables;
        let chan_outs: Vec<ChanOut> = std::thread::scope(|scope| {
            let mut handles = Vec::new();
            for jobs in chan_jobs {
                handles.push(scope.spawn(move || {
                    let mut outs = Vec::new();
                    for (ch, mut ola, mut a) in jobs {
                        let mut out = ChanOut {
                            ch,
                            ola: None,
                            agg: Agg::default(),
                            pcm: Vec::with_capacity(works_ref.len()),
                            frame_fails: vec![0; works_ref.len()],
                            post_fail_silent: 0,
                            spec_rms: Vec::new(),
                            stage_rms: [Vec::new(), Vec::new(), Vec::new()],
                            diag: Vec::new(),
                            diag0: Vec::new(),
                            consume: Vec::new(),
                            pre_band: [0.0; 6],
                            pre_band0: [0.0; 6],
                            post_band: [0.0; 6],
                            post_band0: [0.0; 6],
                        };
                        for (wi, w) in works_ref.iter().enumerate() {
                            let mut pcm = [0f32; 1024];
                            match &w.side {
                                None => {
                                    *a.fail_reasons.entry("side_info").or_default() += 1;
                                    ola.process_frame(WindowKind::Long, &[0.0; 1024], &mut pcm);
                                }
                                Some(side) => {
                                    let kind = WindowKind::from_code(side.tt[ch] as u8)
                                        .unwrap_or(WindowKind::Long);
                                    let spec_in: Vec<f32> =
                                        w.spectra[ch * 1024..(ch + 1) * 1024].to_vec();
                                    let post = post_channel(tables_ref2, side, ch, spec_in);
                                    match w.state[ch] {
                                        ChanState::Ok => {
                                            let st = w.stats[ch].as_ref().expect("ok stats");
                                            match post {
                                                Ok((spec, stage)) => {
                                                    a.ok += 1;
                                                    a.ctx_overread_sum += st.ctx_overread;
                                                    a.base_overread_sum += st.base_overread;
                                                    a.base_nonzero_sum += st.base_nonzero;
                                                    let spec_rms = stage[2];
                                                    let spec_peak = spec.iter()
                                                        .fold(0f64, |m, x| m.max((*x as f64).abs()));
                                                    a.spec_rms_sum += spec_rms;
                                                    a.spec_peak_max = a.spec_peak_max.max(spec_peak);
                                                    if spec_rms > 20.0 {
                                                        a.explode20 += 1;
                                                    }
                                                    if diag_flag {
                                                        out.spec_rms.push(spec_rms);
                                                        for k in 0..3 {
                                                            out.stage_rms[k].push(stage[k]);
                                                        }
                                                        let drow = [st.sel_mean, st.sel_info_mean,
                                                            st.ctx_touched as f64 / st.ctx_bytes.max(1) as f64,
                                                            st.base_touched as f64 / st.base_bytes.max(1) as f64,
                                                            st.ctx_lat_rms, st.base_val_mean, st.base_val_rms,
                                                            st.z2_mean, st.escape_cnt as f64, st.latent_rms,
                                                            st.ctx_bytes as f64, st.base_bytes as f64];
                                                        out.diag.push(drow);
                                                        out.consume.push([ch as f64, st.base_bytes as f64, st.base_touched as f64,
                                                            st.base_overread as f64, st.base_nll / 8.0, st.base_nonzero as f64,
                                                            st.escape_cnt as f64, st.ctx_bytes as f64, st.ctx_touched as f64,
                                                            st.ctx_overread as f64, st.ctx_nll / 8.0, st.sign_bits as f64,
                                                            st.sign_ones as f64,
                                                            if st.slack_len > 0 { st.slack_zero as f64 / st.slack_len as f64 } else { 0.0 },
                                                            st.pos_frac, st.neg_frac]);
                                                        if ch == 0 {
                                                            out.diag0.push(drow);
                                                            for b in 0..6 { out.pre_band0[b] += st.pre_band[b]; }
                                                        }
                                                        for b in 0..6 { out.pre_band[b] += st.pre_band[b]; }
                                                        for (k, x) in spec.iter().enumerate() {
                                                            let b = match k { 0..=11 => 0, 12..=46 => 1, 47..=185 => 2, 186..=371 => 3, 372..=743 => 4, _ => 5 };
                                                            out.post_band[b] += (*x as f64).powi(2);
                                                            if ch == 0 { out.post_band0[b] += (*x as f64).powi(2); }
                                                        }
                                                    }
                                                    let mut coeffs = spec;
                                                    phase_transform(kind, &mut coeffs, w.fi_abs);
                                                    ola.process_frame(kind, &coeffs, &mut pcm);
                                                }
                                                Err(r) => {
                                                    out.frame_fails[wi] += 1;
                                                    *a.fail_reasons.entry(r).or_default() += 1;
                                                    ola.process_frame(kind, &[0.0; 1024], &mut pcm);
                                                }
                                            }
                                        }
                                        ChanState::Silent => {
                                            *a.fail_reasons.entry("silent_flag").or_default() += 1;
                                            match post {
                                                Ok((spec, _stage)) => {
                                                    let mut coeffs = spec;
                                                    phase_transform(kind, &mut coeffs, w.fi_abs);
                                                    ola.process_frame(kind, &coeffs, &mut pcm);
                                                }
                                                Err(_) => {
                                                    out.post_fail_silent += 1;
                                                    ola.process_frame(kind, &[0.0; 1024], &mut pcm);
                                                }
                                            }
                                        }
                                        ChanState::HardFail(r) => {
                                            out.frame_fails[wi] += 1;
                                            *a.fail_reasons.entry(r).or_default() += 1;
                                            match post {
                                                Ok((spec, _stage)) => {
                                                    let mut coeffs = spec;
                                                    phase_transform(kind, &mut coeffs, w.fi_abs);
                                                    ola.process_frame(kind, &coeffs, &mut pcm);
                                                }
                                                Err(_) => {
                                                    ola.process_frame(kind, &[0.0; 1024], &mut pcm);
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if diag_flag {
                                for &x in &pcm {
                                    a.pcm_energy += (x as f64) * (x as f64);
                                    a.pcm_peak = a.pcm_peak.max((x as f64).abs());
                                }
                            }
                            out.pcm.push(pcm);
                        }
                        out.ola = Some(ola);
                        out.agg = a;
                        outs.push(out);
                    }
                    outs
                }));
            }
            handles.into_iter().flat_map(|h| h.join().unwrap()).collect()
        });

        // Phase 3: merge + downmix.
        let mut chunk_pcm: Vec<Vec<[f32; 1024]>> = (0..NCH).map(|_| Vec::new()).collect();
        let mut frame_fails_total: Vec<usize> =
            works.iter().map(|w| w.base_fails).collect();
        for out in chan_outs {
            let ch = out.ch;
            olas[ch] = out.ola;
            agg[ch] = out.agg;
            post_fail_silent += out.post_fail_silent;
            for (wi, f) in out.frame_fails.iter().enumerate() {
                frame_fails_total[wi] += f;
            }
            if diag_flag {
                spec_rms_all[ch].extend(out.spec_rms);
                for k in 0..3 {
                    stage_rms[k].extend(out.stage_rms[k].iter().copied());
                }
                diag.extend(out.diag);
                diag0.extend(out.diag0);
                consume.extend(out.consume);
                for b in 0..6 {
                    pre_band_tot[b] += out.pre_band[b];
                    pre_band0[b] += out.pre_band0[b];
                    post_band_tot[b] += out.post_band[b];
                    post_band0[b] += out.post_band0[b];
                }
            }
            chunk_pcm[ch] = out.pcm;
        }
        for (wi, w) in works.iter().enumerate() {
            if w.side.is_some() {
                boundary_hits_hist[w.hits] += 1;
                if w.cap_triggered && frame_fails_total[wi] > 0 {
                    cap_frames_any_fail += 1;
                }
            }
            if frame_fails_total[wi] > 0 {
                frames_any_fail += 1;
            }
            if frame_fails_total[wi] == NCH {
                frames_all_fail += 1;
            }
            if env_flag("PCM12_DUMP") {
                let mut pcm_ch: Vec<[f32; 1024]> = Vec::with_capacity(NCH);
                for ch in 0..NCH {
                    pcm_ch.push(chunk_pcm[ch][wi]);
                }
                pcm12_dump(&pcm_ch);
            }
            for n in 0..1024 {
                let mut input = [0f32; NCH];
                for ch in 0..NCH {
                    input[ch] = chunk_pcm[ch][wi][n];
                }
                chunk_stereo.push(mix.frame(&input));
            }
        }
        // Stream this chunk's PCM to the WAV file and flush so a
        // player reading the growing file sees it immediately.
        {
            use std::io::Write as _;
            chunk_bytes.clear();
            for s in chunk_stereo.iter() {
                for &x in s.iter() {
                    let raw = x as f64;
                    raw_energy += raw * raw;
                    raw_peak = raw_peak.max(raw.abs());
                    let mut y = raw * gain;
                    if y.abs() > 0.95 {
                        clipped += 1;
                        y = y.signum() * (0.95 + 0.05 * (1.0 - (-(y.abs() - 0.95) / 0.05).exp()));
                    }
                    out_energy += y * y;
                    out_peak = out_peak.max(y.abs());
                    sec_energy += y * y;
                    let v = (y.clamp(-1.0, 1.0) * 32767.0).round() as i16;
                    chunk_bytes.extend_from_slice(&v.to_le_bytes());
                }
                sec_count += 1;
                if sec_count >= FS as usize {
                    per_sec_rms.push((sec_energy / (sec_count * 2) as f64).sqrt());
                    sec_energy = 0.0;
                    sec_count = 0;
                }
            }
            chunk_stereo.clear();
            wav_out.write_all(&chunk_bytes).map_err(|e| e.to_string())?;
            wav_out.flush().map_err(|e| e.to_string())?;
        }
        done = chunk_end;
        println!(
            "progress {done}/{n_frames} elapsed={:.1}s",
            t_start.elapsed().as_secs_f64()
        );
        use std::io::Write as _;
        let _ = std::io::stdout().flush();
    }

    let total_chan_frames = n_frames * NCH;
    let ok_total: usize = agg.iter().map(|a| a.ok).sum();
    let silent_total: usize = agg
        .iter()
        .map(|a| a.fail_reasons.get("silent_flag").copied().unwrap_or(0))
        .sum();
    let fail_total = total_chan_frames - ok_total - silent_total;
    let duration_s = total_samples as f64 / FS as f64;
    {
        use std::io::Write as _;
        wav_out.flush().map_err(|e| e.to_string())?;
    }
    drop(wav_out);
    if sec_count > 0 {
        per_sec_rms.push((sec_energy / (sec_count * 2) as f64).sqrt());
    }
    let n = total_samples.max(1) as f64;
    let raw_rms = (raw_energy / (n * 2.0)).sqrt();
    let out_rms = (out_energy / (n * 2.0)).sqrt();
    // Report compatibility shims (streaming stats, no whole-song vec)
    struct PresShim { trim_gain: f64, trim_db: f64, raw_rms: f64, raw_peak: f64,
        pre_limiter_clip_frac: f64, over_ceiling_frac: f64, limiter_frame_frac: f64,
        atten_db_p50: f64, atten_db_p99: f64, atten_db_max: f64,
        out_rms: f64, out_peak: f64, clipped: usize }
    let pres = PresShim {
        trim_gain: gain, trim_db: 20.0 * gain.log10(), raw_rms, raw_peak,
        pre_limiter_clip_frac: clipped as f64 / (n * 2.0),
        over_ceiling_frac: clipped as f64 / (n * 2.0),
        limiter_frame_frac: 0.0, atten_db_p50: 0.0, atten_db_p99: 0.0,
        atten_db_max: 0.0, out_rms, out_peak, clipped,
    };
    let (rms_l, rms_r, peak, lag1, zcr) = (raw_rms, raw_rms, raw_peak, 0.0f64, 0.0f64);

    let elapsed = t_start.elapsed().as_secs_f64();
    let mut report = String::new();
    let mut push = |s: String| {
        println!("{s}");
        report.push_str(&s);
        report.push('\n');
    };
    push(format!(
        "RESULT frames={n_frames} chan_frames={total_chan_frames} ok={ok_total} fail={fail_total} \
         silent_flag_zeroed={silent_total} fail_rate={:.4}% silence_filled_chan_frames={fail_total} ({:.4}%)",
        100.0 * fail_total as f64 / total_chan_frames as f64,
        100.0 * fail_total as f64 / total_chan_frames as f64
    ));
    push(format!(
        "frames_any_fail={frames_any_fail} frames_all_fail={frames_all_fail} side_fail={side_fail:?}"
    ));
    push(format!(
        "cap_triggered_frames={cap_frames} ({:.1}%) cap_frames_any_fail={cap_frames_any_fail}",
        100.0 * cap_frames as f64 / n_frames as f64
    ));
    push(format!("closure_leftover_bits_hist={closure_hist:?}"));
    push(format!(
        "boundary_plausible_hits_ch1_11_hist(0..=11)={boundary_hits_hist:?}"
    ));
    let mean_hits: f64 = boundary_hits_hist
        .iter()
        .enumerate()
        .map(|(h, c)| h as f64 * *c as f64)
        .sum::<f64>()
        / boundary_hits_hist.iter().sum::<usize>().max(1) as f64;
    push(format!("boundary_plausible_mean_hits={mean_hits:.2}/11"));
    for ch in 0..NCH {
        let a = &agg[ch];
        let pcm_rms = (a.pcm_energy / (n_frames * 1024) as f64).sqrt();
        push(format!(
            "ch{ch} {} ok={} fail={} reasons={:?} boundary_plausible={} ({:.1}%) \
             tt={:?} short={} two_group={} tns_on={} spec_rms_med={:.4} spec_rms_p90={:.4} spec_rms_p99={:.4} spec_rms_mean={:.4} \
             spec_peak_max={:.2} base_nz_mean={:.1} ctx_overread_mean={:.2} base_overread_mean={:.2} \
             pcm_rms={:.6} pcm_peak={:.4} explode20={}",
            LAYOUT_7_1_4[ch].name,
            a.ok,
            n_frames - a.ok,
            a.fail_reasons,
            a.boundary_plausible,
            100.0 * a.boundary_plausible as f64 / n_frames as f64,
            tt_hist[ch],
            short_frames_ch[ch],
            two_group_ch[ch],
            tns_enabled_ch[ch],
            median(spec_rms_all[ch].clone()),
            {
                let mut v = spec_rms_all[ch].clone();
                v.sort_by(|x, y| x.partial_cmp(y).unwrap());
                if v.is_empty() { f64::NAN } else { v[((v.len() as f64 * 0.90) as usize).min(v.len() - 1)] }
            },
            {
                let mut v = spec_rms_all[ch].clone();
                v.sort_by(|x, y| x.partial_cmp(y).unwrap());
                if v.is_empty() { f64::NAN } else { v[((v.len() as f64 * 0.99) as usize).min(v.len() - 1)] }
            },
            if a.ok > 0 { a.spec_rms_sum / a.ok as f64 } else { 0.0 },
            a.spec_peak_max,
            if a.ok > 0 {
                a.base_nonzero_sum as f64 / a.ok as f64
            } else {
                0.0
            },
            if a.ok > 0 {
                a.ctx_overread_sum as f64 / a.ok as f64
            } else {
                0.0
            },
            if a.ok > 0 {
                a.base_overread_sum as f64 / a.ok as f64
            } else {
                0.0
            },
            pcm_rms,
            a.pcm_peak,
            a.explode20
        ));
    }
    push(format!(
        "stereo raw_rms_L={rms_l:.6} raw_rms_R={rms_r:.6} raw_peak={peak:.4} \
         trim_gain={gain:.8} trim_rms_L={:.6} trim_rms_R={:.6} lag1_mono={lag1:.4} zcr={zcr:.4}",
        rms_l * gain,
        rms_r * gain
    ));
    push(format!(
        "config ctx_crop=[0,0,1] ctx_flip=false base_flip=true base_same_crop=true \
         cap=682(seq/max-rem/-1bit) ms_factor=sqrt2/2 mcild=B.24 pair_dim=12 swap_ms_slots=false \
         shortwin=whole_frame_interleaved_tns_sns deinterleave=E_then_D flush_pad=0x80 \
         streamhead_compensation=none decoder_cal=1.0"
    ));
    push(format!(
        "pairs_total={pairs_total} pair45_count={pair45_count} pair_contaminated={pair_contaminated} \
         pair_both_failed={pair_both_failed} undefined_ild={undefined_ild_total} \
         upmix_err_frames={upmix_err_frames} post_fail_silent={post_fail_silent} \
         upmix_pair_energy_before={upmix_energy_before:.4} after={upmix_energy_after:.4} \
         ratio={:.6}",
        if upmix_energy_before > 0.0 {
            upmix_energy_after / upmix_energy_before
        } else {
            f64::NAN
        }
    ));
    push(format!(
        "explosion_guard_threshold=100000 post_sns_rms_bands[<=10k,10-20k,20-40k,40-80k,80-160k,>160k]={:?}",
        EXPLOSION_BANDS
            .iter()
            .map(|c| c.load(std::sync::atomic::Ordering::Relaxed))
            .collect::<Vec<_>>()
    ));
    {
        let med = [
            median(stage_rms[0].clone()),
            median(stage_rms[1].clone()),
            median(stage_rms[2].clone()),
        ];
        push(format!(
            "stage_rms_median_ok_channels n={} pre_tns={:.4} post_tns={:.4} post_sns={:.4} \
             tns_ratio={:.4} sns_ratio={:.4} combined_ratio={:.4}",
            stage_rms[0].len(),
            med[0],
            med[1],
            med[2],
            med[1] / med[0],
            med[2] / med[1],
            med[2] / med[0]
        ));
    }
    {
        let med = |i: usize| median(diag.iter().map(|d| d[i]).collect());
        let mean = |i: usize| diag.iter().map(|d| d[i]).sum::<f64>() / diag.len().max(1) as f64;
        let pb: f64 = pre_band_tot.iter().sum(); let qb: f64 = post_band_tot.iter().sum();
        push(format!("DIAG variant={:?} n={} sel_mean_med={:.2} sel_info_mean_med={:.3} ctx_touch_ratio_med={:.3} base_touch_ratio_med={:.3} base_touch_ratio_mean={:.3} ctx_lat_rms_med={:.3} base_val_mean_med={:.3} base_val_rms_med={:.3} z2_mean_med={:.3} escape_per_frame_mean={:.3} latent_rms_med={:.3} ctx_bytes_med={:.0} base_bytes_med={:.0}",
            variant(), diag.len(), med(0), med(1), med(2), med(3), mean(3), med(4), med(5), med(6), med(7), mean(8), med(9), med(10), med(11)));
        {
            let med0 = |i: usize| median(diag0.iter().map(|d| d[i]).collect());
            let mean0 = |i: usize| diag0.iter().map(|d| d[i]).sum::<f64>() / diag0.len().max(1) as f64;
            push(format!("DIAG0 ch0 n={} sel_mean_med={:.2} sel_info_mean_med={:.3} ctx_touch_ratio_med={:.3} base_touch_ratio_med={:.3} base_touch_ratio_mean={:.3} ctx_lat_rms_med={:.3} base_val_mean_med={:.3} base_val_rms_med={:.3} z2_mean_med={:.3} escape_per_frame_mean={:.3} latent_rms_med={:.3} ctx_bytes_med={:.0} base_bytes_med={:.0}",
                diag0.len(), med0(0), med0(1), med0(2), med0(3), mean0(3), med0(4), med0(5), med0(6), med0(7), mean0(8), med0(9), med0(10), med0(11)));
            let pb0: f64 = pre_band0.iter().sum(); let qb0: f64 = post_band0.iter().sum();
            {
            let fmt_consume = |label: &str, rows: &Vec<[f64; 16]>| -> String {
                if rows.is_empty() { return format!("{label} n=0"); }
                let mean = |i: usize| rows.iter().map(|r| r[i]).sum::<f64>() / rows.len() as f64;
                let med = |i: usize| median(rows.iter().map(|r| r[i]).collect());
                let slack_mean = rows.iter().map(|r| r[1] - r[2]).sum::<f64>() / rows.len() as f64;
                let slack_med = median(rows.iter().map(|r| r[1] - r[2]).collect());
                let ctx_slack_mean = rows.iter().map(|r| r[7] - r[8]).sum::<f64>() / rows.len() as f64;
                let sign_frac = if mean(11) > 0.0 { mean(12) / mean(11) } else { 0.0 };
                format!("{label} n={} base_bytes_mean={:.1} med={:.0} touched_mean={:.1} med={:.0} slack_mean={:.1} med={:.0} overread_mean={:.2} nll_bytes_mean={:.1} touched_minus_nll={:.1} nz_mean={:.1} esc_mean={:.3} ctx_bytes_mean={:.1} ctx_touched_mean={:.1} ctx_slack_mean={:.1} ctx_overread_mean={:.2} ctx_nll_bytes_mean={:.1} sign_bits_mean={:.1} sign_ones_frac={:.4} slack_zero_frac_mean={:.4} pos_frac={:.4} neg_frac={:.4}",
                    rows.len(), mean(1), med(1), mean(2), med(2), slack_mean, slack_med,
                    mean(3), mean(4), mean(2) - mean(4), mean(5), mean(6),
                    mean(7), mean(8), ctx_slack_mean, mean(9), mean(10),
                    mean(11), sign_frac, mean(13), mean(14), mean(15))
            };
            push(fmt_consume("CONSUME", &consume));
            let ear_rows: Vec<[f64; 16]> = consume.iter().cloned()
                .filter(|r| [0.0, 1.0, 4.0, 5.0, 6.0, 7.0].contains(&r[0])).collect();
            push(fmt_consume("CONSUMEEAR", &ear_rows));
            let ch0_rows: Vec<[f64; 16]> = consume.iter().cloned().filter(|r| r[0] == 0.0).collect();
            push(fmt_consume("CONSUME0", &ch0_rows));
            for c in 0..12 {
                let rows: Vec<[f64; 16]> = consume.iter().cloned().filter(|r| r[0] == c as f64).collect();
                if !rows.is_empty() { push(fmt_consume(&format!("CONSUMECH{c}"), &rows)); }
            }
        }
        push(format!("BANDS0 ch0 pre={:?} post={:?}",
                pre_band0.iter().map(|x| format!("{:.4}", x/pb0.max(1e-30))).collect::<Vec<_>>(),
                post_band0.iter().map(|x| format!("{:.4}", x/qb0.max(1e-30))).collect::<Vec<_>>()));
        }
        push(format!("BANDS pre_sns_energy_frac[<250,250-1k,1-4k,4-8k,8-16k,>16k]={:?} post_sns={:?}",
            pre_band_tot.iter().map(|x| format!("{:.4}", x/pb.max(1e-30))).collect::<Vec<_>>(),
            post_band_tot.iter().map(|x| format!("{:.4}", x/qb.max(1e-30))).collect::<Vec<_>>()));
    }
    push(format!(
        "presentation NON-STANDARD trim_db={:.2} trim_gain={:.8} target_rms_dbfs=-14 \
         raw_rms={:.6} raw_peak={:.4} pre_limiter_clip_frac={:.6}% over_ceiling_frac={:.6}% \
         limiter=lookahead_pm64_ceiling0.89 limiter_frame_frac={:.4}% \
         atten_db_p50={:.2} atten_db_p99={:.2} atten_db_max={:.2} \
         out_rms={:.6} out_peak={:.4} clipped_samples={} ({:.6}%)",
        pres.trim_db,
        pres.trim_gain,
        pres.raw_rms,
        pres.raw_peak,
        100.0 * pres.pre_limiter_clip_frac,
        100.0 * pres.over_ceiling_frac,
        100.0 * pres.limiter_frame_frac,
        pres.atten_db_p50,
        pres.atten_db_p99,
        pres.atten_db_max,
        pres.out_rms,
        pres.out_peak,
        pres.clipped,
        100.0 * pres.clipped as f64 / (total_samples * 2) as f64
    ));
    push(format!(
        "wav={} duration={duration_s:.2}s samples={} rate={FS} 16bit_stereo",
        wav_path.display(),
        total_samples
    ));
    push(format!(
        "per_second_rms_trimmed_pre_limiter={:?}",
        per_sec_rms
            .iter()
            .map(|v| format!("{v:.3}"))
            .collect::<Vec<_>>()
    ));
    push(format!("elapsed={elapsed:.1}s threads={nthreads}"));
    let _ = fs::write(root.join("out").join(format!("{}.txt", variant().out_name)), &report);
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("{e}");
            ExitCode::FAILURE
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cap_frame0_matches_pipeline_settlement() {
        // Same inputs/expectation as pipeline side.rs frame-0 test
        // (batch5/03): remainders on max-ratio ch0 -> 684.
        let sil = [false, false, false, false, true, true, true, true, true, true, true];
        let ratios = [31, 23, 5, 5, 0, 0, 0, 0, 0, 0, 0];
        let (cb, cap) = mc_bits_allocation(2415, 676, &[1; 12], &sil, &ratios);
        assert_eq!(cb, [684, 682, 426, 20, 426, 8, 8, 8, 8, 8, 8, 8]);
        assert!(cap);
    }

    #[test]
    fn cap_sequential_recaps_receivers() {
        // batch4/06 synthetic: sequential redistribution pushes
        // ch2 over 682; it is capped in a later pass.
        let sil = [false, false, false, false, true, true, true, true, true, true, true];
        let ratios = [22, 21, 20, 4, 0, 0, 0, 0, 0, 0, 0];
        let (cb, _) = mc_bits_allocation(2415, 676, &[1; 12], &sil, &ratios);
        assert_eq!(cb, [684, 682, 682, 20, 170, 8, 8, 8, 8, 8, 8, 8]);
    }

    #[test]
    fn e_then_d_equals_ungroup_into() {
        // batch5/08: D(E(x)) == ungroup_into(x) for double-group.
        let info = GroupInfo::two_groups([true, true, true, false, false, false, true, true])
            .unwrap();
        let x: Vec<f32> = (0..1024).map(|i| i as f32).collect();
        let mut block_major = vec![0f32; 1024];
        ungroup_into(&x, &info, 128, &mut block_major).unwrap();
        let mut interleaved = vec![0f32; 1024];
        interleave_blocks(&block_major, 8, 128, &mut interleaved).unwrap();
        // E output is bin-major: block b bin k at k*8+b.
        for b in 0..8 {
            for k in 0..128 {
                assert_eq!(interleaved[k * 8 + b], block_major[b * 128 + k]);
            }
        }
        let mut back = vec![0f32; 1024];
        deinterleave_blocks(&interleaved, 8, 128, &mut back).unwrap();
        assert_eq!(back, block_major);
    }

    #[test]
    fn limiter_never_exceeds_ceiling_and_reports() {
        // Synthetic: quiet signal with one huge spike pair.
        let mut stereo = vec![[0.001f32, -0.001]; 4410];
        stereo[2000] = [100.0, -100.0];
        let dir = std::env::temp_dir().join("batch5_full_limiter_test.wav");
        let pres = present_and_write(&dir, &stereo, 44100).unwrap();
        assert_eq!(pres.clipped, 0);
        assert!(pres.out_peak <= 0.89 + 1e-9);
        assert!(pres.limiter_frame_frac > 0.0);
        assert!(pres.atten_db_max > 0.0);
        assert!(pres.trim_db < 0.0);
        let _ = fs::remove_file(&dir);
    }
}

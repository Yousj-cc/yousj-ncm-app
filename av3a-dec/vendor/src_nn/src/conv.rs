//! 1-D transposed convolution (the upsampling CNN of §7.3.3.4/§7.3.3.10).
//!
//! Definition used here (scatter form, stated once and pinned by
//! hand-computed tests): input sample `x[ic][i]` contributes to output
//! positions `p = i·stride + t − crop_left` for taps `t = 0..kernel`,
//! with weight `W[oc][ic][t]`, dropping contributions outside
//! `0..out_len`, where
//! `out_len = (in_len − 1)·stride + kernel − crop_left − crop_right`.
//! Bias is added after the convolution sum, before any activation.
//! Contributions landing outside `0..out_len` are dropped, which is
//! exactly zero padding; clamp/reflect/wrap padding were rejected
//! on the silent frame (they only add edge spikes — batch 3,
//! task 07).
//!
//! Crop alignment and kernel-tap orientation are settled
//! configuration, not free parameters (batch 3, tasks 06/07/13;
//! see `SPEC.md` §4): [`same_crops`] same-style alignment, and
//! per-network `flip_kernel` (context `false`, base `true` — see
//! [`crate::TopologyOptions`]). Both remain explicit fields so
//! alignment experiments can still vary them.

use crate::{check_weights, Error, FeatureMap, Result};

/// Flat order of an injected kernel slice.
///
/// **Settled: the appendix B print order is
/// [`WeightLayout::KOutIn`]** (`[k][out][in]`, tap outermost,
/// in-channel innermost), adjudicated by the silent frame against
/// the transcribed weights (batch 3, tasks 06/13): with zero
/// latent input the base decoder output is mean −0.003 / RMS 0.131
/// under `KOutIn` (base flip `true`) versus mean +1.710 /
/// RMS 2.565 under the previous default `OutKIn`, and the context
/// decoder output sits at mean 0.117 / dev-from-0.11 0.029 versus
/// 0.048 / 0.143. Tap-RMS profiles of B.10/B.14/B.18 corroborate:
/// only the `KOutIn` slicing shows the trained centre-heavy,
/// last-tap-near-zero profile. All six permutations remain
/// supported for alignment experiments; non-`KOutIn` values are
/// known-wrong for appendix B tables.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WeightLayout {
    /// `((oc·k) + t)·in + ic` — previous default, overturned
    /// (silent-frame evidence above); retained for experiments.
    OutKIn,
    /// `((t·out) + oc)·in + ic` — **settled appendix B print
    /// order** and the default.
    KOutIn,
    /// `((oc·in) + ic)·k + t`
    OutInK,
    /// `((ic·out) + oc)·k + t`
    InOutK,
    /// `((ic·k) + t)·out + oc`
    InKOut,
    /// `((t·in) + ic)·out + oc`
    KInOut,
}

impl Default for WeightLayout {
    fn default() -> Self {
        WeightLayout::KOutIn
    }
}

/// "Same"-style crops: `crop_left = (kernel − 1) / 2`,
/// `crop_right = kernel − 1 − crop_left − (stride − 1)`, so that
/// `out_len = in_len · stride`. For the standard layers:
/// k=3,s=2 → (1,0); k=3,s=1 → (1,1); k=5,s=2 → (2,1).
/// This is the **base decoder's** settled alignment (batch 3,
/// tasks 06/07) and the old context alignment. The context
/// decoder no longer uses it: batch5/01 loud-frame downstream
/// adjudication settled context crop_left=[0,0,1] with flip off
/// (see `TopologyOptions::context_crop_left`); same-crop here
/// remains for base layers and old-scan variants. Mirror
/// equivalence: flip + mirrored crop is indistinguishable on
/// silent statistics, which is why the representative had to be
/// settled on loud frames, not the silent anchor.
pub fn same_crops(kernel: usize, stride: usize) -> Result<(usize, usize)> {
    if kernel == 0 || stride == 0 || stride > kernel {
        return Err(Error::InvalidConfig {
            field: "same_crops requires 1 <= stride <= kernel",
        });
    }
    let crop_left = (kernel - 1) / 2;
    let crop_right = kernel - 1 - crop_left - (stride - 1);
    Ok((crop_left, crop_right))
}

/// One transposed-CNN layer's convolution (activation lives in
/// [`crate::Layer`]). Weights are copied in at construction and
/// validated for length and finiteness; they are never hardcoded.
#[derive(Debug, Clone)]
pub struct TransposedConv1d {
    pub in_channels: usize,
    pub out_channels: usize,
    pub kernel_size: usize,
    pub stride: usize,
    pub crop_left: usize,
    pub crop_right: usize,
    pub layout: WeightLayout,
    /// Reverse tap order when indexing weights (`t → kernel−1−t`).
    /// Settled per network under same crop: context layers
    /// `false`, base layers `true` (see [`crate::TopologyOptions`]).
    pub flip_kernel: bool,
    weights: Vec<f32>,
    bias: Option<Vec<f32>>,
}

impl TransposedConv1d {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        in_channels: usize,
        out_channels: usize,
        kernel_size: usize,
        stride: usize,
        crop_left: usize,
        crop_right: usize,
        layout: WeightLayout,
        flip_kernel: bool,
        kernel_weights: &[f32],
        bias: Option<&[f32]>,
    ) -> Result<Self> {
        if in_channels == 0 || out_channels == 0 || kernel_size == 0 || stride == 0 {
            return Err(Error::InvalidConfig {
                field: "conv dimensions/stride must be non-zero",
            });
        }
        let expected = in_channels
            .checked_mul(out_channels)
            .and_then(|n| n.checked_mul(kernel_size))
            .ok_or(Error::InvalidConfig {
                field: "conv weight count overflow",
            })?;
        check_weights("kernel", kernel_weights, expected)?;
        let bias = match bias {
            Some(b) => {
                check_weights("bias", b, out_channels)?;
                Some(b.to_vec())
            }
            None => None,
        };
        // Canonicalize once at injection into [ic][tap][oc] order
        // (applying layout + flip here), so the forward loop's
        // innermost output-channel run is contiguous. Values and
        // per-output accumulation order are unchanged; only storage
        // order differs.
        let mut weights = vec![0.0f32; expected];
        for oc in 0..out_channels {
            for ic in 0..in_channels {
                for tap in 0..kernel_size {
                    let t = if flip_kernel {
                        kernel_size - 1 - tap
                    } else {
                        tap
                    };
                    let (i, o, k) = (in_channels, out_channels, kernel_size);
                    let src = match layout {
                        WeightLayout::OutKIn => ((oc * k) + t) * i + ic,
                        WeightLayout::KOutIn => ((t * o) + oc) * i + ic,
                        WeightLayout::OutInK => ((oc * i) + ic) * k + t,
                        WeightLayout::InOutK => ((ic * o) + oc) * k + t,
                        WeightLayout::InKOut => ((ic * k) + t) * o + oc,
                        WeightLayout::KInOut => ((t * i) + ic) * o + oc,
                    };
                    weights[((ic * kernel_size) + tap) * out_channels + oc] = kernel_weights[src];
                }
            }
        }
        Ok(Self {
            in_channels,
            out_channels,
            kernel_size,
            stride,
            crop_left,
            crop_right,
            layout,
            flip_kernel,
            weights,
            bias,
        })
    }

    pub fn weight_count(&self) -> usize {
        self.weights.len()
    }

    pub fn output_len(&self, in_len: usize) -> Result<usize> {
        if in_len == 0 {
            return Err(Error::InvalidConfig {
                field: "input length must be non-zero",
            });
        }
        let raw = (in_len - 1)
            .checked_mul(self.stride)
            .and_then(|n| n.checked_add(self.kernel_size))
            .ok_or(Error::InvalidConfig {
                field: "output length overflow",
            })?;
        raw.checked_sub(self.crop_left + self.crop_right)
            .filter(|&n| n > 0)
            .ok_or(Error::InvalidConfig {
                field: "crops erase the whole output",
            })
    }

    /// Forward pass.
    ///
    /// Accumulation order (precision contract, pinned by tests):
    /// for each output channel `oc` ascending, each output position
    /// `p` ascending: `acc = 0.0f32`; for each input channel `ic`
    /// ascending, each contributing input position `i` ascending
    /// (tap `t = p + crop_left − i·stride` is then determined):
    /// `acc += x[ic][i] * W[oc][ic][t]` as separate `f32` multiply
    /// and add (never `mul_add`); finally `acc += bias[oc]` last.
    /// The implementation scatters contributions in `(ic, i, tap)`
    /// loop order into a `[p][oc]` buffer, which visits each output
    /// element's contributions in exactly the `(ic, i)` ascending
    /// sequence above — so results are bit-identical to the gather
    /// form (pinned by the accumulation-order test and bench
    /// checksum), while the innermost `oc` run is contiguous.
    pub fn forward(&self, input: &FeatureMap) -> Result<FeatureMap> {
        if input.channels != self.in_channels {
            return Err(Error::ShapeMismatch {
                field: "conv input",
                expected_channels: self.in_channels,
                expected_len: input.len,
                actual_channels: input.channels,
                actual_len: input.len,
            });
        }
        let out_len = self.output_len(input.len)?;
        let oc_n = self.out_channels;
        // Accumulator in [p][oc] order for a contiguous innermost run.
        let mut buf = vec![0.0f32; out_len * oc_n];
        for ic in 0..self.in_channels {
            let x = &input.data[ic * input.len..(ic + 1) * input.len];
            for i in 0..input.len {
                let xv = x[i];
                for tap in 0..self.kernel_size {
                    let p = i as i64 * self.stride as i64 + tap as i64 - self.crop_left as i64;
                    if p < 0 || p >= out_len as i64 {
                        continue;
                    }
                    let w = &self.weights[((ic * self.kernel_size) + tap) * oc_n
                        ..((ic * self.kernel_size) + tap + 1) * oc_n];
                    let acc = &mut buf[p as usize * oc_n..(p as usize + 1) * oc_n];
                    for oc in 0..oc_n {
                        acc[oc] += xv * w[oc];
                    }
                }
            }
        }
        // Bias last, then transpose [p][oc] -> channel-major [oc][p].
        let mut out = FeatureMap::zeros(oc_n, out_len)?;
        for p in 0..out_len {
            for oc in 0..oc_n {
                let mut v = buf[p * oc_n + oc];
                if let Some(bias) = &self.bias {
                    v += bias[oc];
                }
                out.data[oc * out_len + p] = v;
            }
        }
        Ok(out)
    }
}

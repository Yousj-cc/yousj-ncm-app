//! Layer/network assembly and the two standard decoder topologies
//! with their appendix B weight-table mapping.
//!
//! Weight injection is the only way parameters enter: constructors
//! take slices (or named appendix B tables) and validate every
//! length against the topology. There are no built-in/placeholder
//! weights — an absent table is [`Error::MissingWeights`], per the
//! architecture rule that untranscribed weights must never silently
//! decode as noise.

use crate::conv::{same_crops, TransposedConv1d, WeightLayout};
use crate::igdn::Igdn;
use crate::{Error, FeatureMap, Result};

/// Kernel+bias slices for one layer.
#[derive(Debug, Clone, Copy)]
pub struct ConvWeights<'a> {
    pub kernel: &'a [f32],
    pub bias: &'a [f32],
}

/// IGDN beta+gamma slices for one layer.
#[derive(Debug, Clone, Copy)]
pub struct IgdnWeights<'a> {
    pub beta: &'a [f32],
    pub gamma: &'a [f32],
}

/// One base-decoder layer: convolution plus optional IGDN
/// (layers 1–3 have IGDN, layer 4 does not).
#[derive(Debug, Clone, Copy)]
pub struct BaseLayerWeights<'a> {
    pub conv: ConvWeights<'a>,
    pub igdn: Option<IgdnWeights<'a>>,
}

/// Alignment choices for the two decoder networks.
///
/// The defaults are **settled** (batch 3, tasks 06/07/13; see
/// `docs/MILESTONE-3.md` and `SPEC.md` §4), adjudicated by the
/// silent frame (all centre symbols → zero latent) against the
/// transcribed appendix B weights:
///
/// - `layout = KOutIn`: the appendix B print order is
///   `[k][out][in]`. The previous default `OutKIn` gave a silent
///   base spectrum of mean +1.710 / RMS 2.565; `KOutIn` gives
///   mean −0.003 / RMS 0.131. The old default is overturned.
/// - Kernel flip is **per network**: context `false`, base `true`,
///   with zero padding (out-of-range contributions dropped).
///   Context crop_left is **[0, 0, 1]** (batch5/01 loud-frame
///   downstream adjudication: full-song ch0 audio lag1 0.401 ->
///   0.795 vs the old same-crop [1, 1, 1]; flip stays off, base
///   stays same-crop k5s2→crop_left 2 pending its own case).
///   Flip and crop form a mirror equivalence class the silent
///   frame cannot split, so the silent anchor moved with the
///   representative (dev-from-0.11 0.02860 -> 0.03173, sel row
///   mean 1.175 -> 1.304); do not judge this as a regression
///   against the old anchor.
/// - `gamma_transposed = false`: undecidable and irrelevant on
///   real weights — every gamma value is ≤ 2.63e-6, so transposing
///   changes no output bit (batch 3, tasks 06/07). The switch is
///   retained for the eventual formula-page check.
///
/// One `TopologyOptions` value may be passed to both decoders:
/// [`ContextDecoder`] reads `context_flip_kernel`,
/// [`BaseDecoder`] reads `base_flip_kernel`, so the default value
/// is correct for both. Non-default values exist for alignment
/// experiments only.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TopologyOptions {
    pub layout: WeightLayout,
    /// Kernel tap reversal for the context decoder (settled: `false`).
    pub context_flip_kernel: bool,
    /// Kernel tap reversal for the base decoder (settled: `true`).
    pub base_flip_kernel: bool,
    /// Context-decoder crop_left per layer (settled [0, 0, 1],
    /// batch5/01). crop_right = kernel - stride - crop_left.
    /// The base decoder ignores this and keeps same-crop.
    pub context_crop_left: [usize; 3],
    pub gamma_transposed: bool,
}

impl Default for TopologyOptions {
    fn default() -> Self {
        Self {
            layout: WeightLayout::KOutIn,
            context_flip_kernel: false,
            base_flip_kernel: true,
            context_crop_left: [0, 0, 1],
            gamma_transposed: false,
        }
    }
}

impl TopologyOptions {
    /// Same flip for both networks and old same-crop context
    /// alignment [1, 1, 1]. This is **not** the settled
    /// configuration (the settled flips differ per network and
    /// context crop is [0, 0, 1]); it exists for variant scans
    /// (old scan semantics) and for migrating pre-batch-4 code
    /// that set a single `flip_kernel` for both decoders.
    pub fn uniform(layout: WeightLayout, flip_kernel: bool, gamma_transposed: bool) -> Self {
        Self {
            layout,
            context_flip_kernel: flip_kernel,
            base_flip_kernel: flip_kernel,
            context_crop_left: [1, 1, 1],
            gamma_transposed,
        }
    }
}

#[derive(Debug, Clone)]
pub enum LayerActivation {
    None,
    Relu,
    Igdn(Igdn),
}

/// Transposed convolution + activation.
#[derive(Debug, Clone)]
pub struct Layer {
    pub conv: TransposedConv1d,
    pub activation: LayerActivation,
}

impl Layer {
    pub fn forward(&self, input: &FeatureMap) -> Result<FeatureMap> {
        let mut out = self.conv.forward(input)?;
        match &self.activation {
            LayerActivation::None => {}
            LayerActivation::Relu => {
                for v in &mut out.data {
                    if *v < 0.0 {
                        *v = 0.0;
                    }
                }
            }
            LayerActivation::Igdn(igdn) => igdn.apply_in_place(&mut out)?,
        }
        Ok(out)
    }
}

/// A chain of layers, validated for channel chaining at construction.
#[derive(Debug, Clone)]
pub struct Network {
    layers: Vec<Layer>,
}

impl Network {
    pub fn new(layers: Vec<Layer>) -> Result<Self> {
        if layers.is_empty() {
            return Err(Error::InvalidConfig {
                field: "network must have at least one layer",
            });
        }
        for pair in layers.windows(2) {
            if pair[0].conv.out_channels != pair[1].conv.in_channels {
                return Err(Error::InvalidConfig {
                    field: "adjacent layers do not chain (channel mismatch)",
                });
            }
        }
        for layer in &layers {
            if let LayerActivation::Igdn(igdn) = &layer.activation {
                if igdn.channels != layer.conv.out_channels {
                    return Err(Error::InvalidConfig {
                        field: "IGDN channels must equal layer output channels",
                    });
                }
            }
        }
        Ok(Self { layers })
    }

    pub fn layers(&self) -> &[Layer] {
        &self.layers
    }

    pub fn forward(&self, input: &FeatureMap) -> Result<FeatureMap> {
        let mut cur = self.layers[0].forward(input)?;
        for layer in &self.layers[1..] {
            cur = layer.forward(&cur)?;
        }
        Ok(cur)
    }
}

fn make_layer(
    in_ch: usize,
    out_ch: usize,
    kernel: usize,
    stride: usize,
    opts: TopologyOptions,
    flip_kernel: bool,
    crop_left_override: Option<usize>,
    w: ConvWeights<'_>,
    activation: LayerActivation,
) -> Result<Layer> {
    let (same_left, same_right) = same_crops(kernel, stride)?;
    let (crop_left, crop_right) = match crop_left_override {
        Some(left) => {
            let total = same_left + same_right; // = kernel - stride
            if left > total {
                return Err(Error::InvalidConfig {
                    field: "context_crop_left exceeds kernel - stride",
                });
            }
            (left, total - left)
        }
        None => (same_left, same_right),
    };
    let conv = TransposedConv1d::new(
        in_ch,
        out_ch,
        kernel,
        stride,
        crop_left,
        crop_right,
        opts.layout,
        flip_kernel,
        w.kernel,
        Some(w.bias),
    )?;
    Ok(Layer { conv, activation })
}

fn lookup<'a>(tables: &[(&str, &'a [f32])], name: &'static str) -> Result<&'a [f32]> {
    tables
        .iter()
        .find(|(n, _)| *n == name)
        .map(|(_, v)| *v)
        .filter(|v| !v.is_empty())
        .ok_or(Error::MissingWeights { field: name })
}

/// Context decoder (§7.3.3.4, table 15): `16ch × 16 → 16ch × 64`.
/// Weights are appendix B tables B.2–B.7.
#[derive(Debug, Clone)]
pub struct ContextDecoder {
    net: Network,
}

impl ContextDecoder {
    pub const IN_CHANNELS: usize = 16;
    pub const IN_LEN: usize = 16;
    pub const OUT_CHANNELS: usize = 16;
    pub const OUT_LEN: usize = 64;
    /// (in, out, kernel, stride) per layer.
    pub const TOPOLOGY: [(usize, usize, usize, usize); 3] =
        [(16, 16, 3, 2), (16, 16, 3, 2), (16, 16, 3, 1)];

    pub fn from_weights(layers: [ConvWeights<'_>; 3]) -> Result<Self> {
        Self::from_weights_with_options(layers, TopologyOptions::default())
    }

    pub fn from_weights_with_options(
        layers: [ConvWeights<'_>; 3],
        opts: TopologyOptions,
    ) -> Result<Self> {
        let acts = [
            LayerActivation::Relu,
            LayerActivation::Relu,
            LayerActivation::None,
        ];
        let mut built = Vec::with_capacity(3);
        for (i, w) in layers.into_iter().enumerate() {
            let (in_ch, out_ch, k, s) = Self::TOPOLOGY[i];
            built.push(make_layer(
                in_ch,
                out_ch,
                k,
                s,
                opts,
                opts.context_flip_kernel,
                Some(opts.context_crop_left[i]),
                w,
                acts[i].clone(),
            )?);
        }
        Ok(Self {
            net: Network::new(built)?,
        })
    }

    /// Inject by appendix B table name (`"B.2"` … `"B.7"`).
    /// A missing/empty table is [`Error::MissingWeights`].
    pub fn from_appendix_b_tables(tables: &[(&str, &[f32])]) -> Result<Self> {
        Self::from_appendix_b_tables_with_options(tables, TopologyOptions::default())
    }

    pub fn from_appendix_b_tables_with_options(
        tables: &[(&str, &[f32])],
        opts: TopologyOptions,
    ) -> Result<Self> {
        let layers = [
            ConvWeights {
                kernel: lookup(tables, "B.2")?,
                bias: lookup(tables, "B.3")?,
            },
            ConvWeights {
                kernel: lookup(tables, "B.4")?,
                bias: lookup(tables, "B.5")?,
            },
            ConvWeights {
                kernel: lookup(tables, "B.6")?,
                bias: lookup(tables, "B.7")?,
            },
        ];
        Self::from_weights_with_options(layers, opts)
    }

    pub fn forward(&self, input: &FeatureMap) -> Result<FeatureMap> {
        check_shape(
            "context decoder input",
            input,
            Self::IN_CHANNELS,
            Self::IN_LEN,
        )?;
        let out = self.net.forward(input)?;
        debug_assert_eq!((out.channels, out.len), (Self::OUT_CHANNELS, Self::OUT_LEN));
        Ok(out)
    }
}

/// Base decoder (§7.3.3.10, table 16): `16ch × 64 → 1ch × 1024`
/// reconstructed MDCT coefficients. Weights are appendix B
/// tables B.10–B.23.
#[derive(Debug, Clone)]
pub struct BaseDecoder {
    net: Network,
}

impl BaseDecoder {
    pub const IN_CHANNELS: usize = 16;
    pub const IN_LEN: usize = 64;
    pub const OUT_CHANNELS: usize = 1;
    pub const OUT_LEN: usize = 1024;
    /// (in, out, kernel, stride) per layer.
    pub const TOPOLOGY: [(usize, usize, usize, usize); 4] =
        [(16, 8, 5, 2), (8, 4, 5, 2), (4, 2, 5, 2), (2, 1, 5, 2)];

    pub fn from_weights(layers: [BaseLayerWeights<'_>; 4]) -> Result<Self> {
        Self::from_weights_with_options(layers, TopologyOptions::default())
    }

    pub fn from_weights_with_options(
        layers: [BaseLayerWeights<'_>; 4],
        opts: TopologyOptions,
    ) -> Result<Self> {
        let mut built = Vec::with_capacity(4);
        for (i, w) in layers.into_iter().enumerate() {
            let (in_ch, out_ch, k, s) = Self::TOPOLOGY[i];
            let activation = match (i, w.igdn) {
                (3, None) => LayerActivation::None,
                (3, Some(_)) => {
                    return Err(Error::InvalidConfig {
                        field: "base layer 4 has no IGDN in the standard topology",
                    })
                }
                (_, Some(g)) => LayerActivation::Igdn(Igdn::new(
                    out_ch,
                    g.beta,
                    g.gamma,
                    opts.gamma_transposed,
                )?),
                (_, None) => {
                    return Err(Error::MissingWeights {
                        field: "base layers 1-3 require IGDN beta/gamma",
                    })
                }
            };
            built.push(make_layer(
                in_ch,
                out_ch,
                k,
                s,
                opts,
                opts.base_flip_kernel,
                None, // base keeps same-crop (batch5/01: base not bundled)
                w.conv,
                activation,
            )?);
        }
        Ok(Self {
            net: Network::new(built)?,
        })
    }

    /// Inject by appendix B table name (`"B.10"` … `"B.23"`).
    /// A missing/empty table is [`Error::MissingWeights`].
    pub fn from_appendix_b_tables(tables: &[(&str, &[f32])]) -> Result<Self> {
        Self::from_appendix_b_tables_with_options(tables, TopologyOptions::default())
    }

    pub fn from_appendix_b_tables_with_options(
        tables: &[(&str, &[f32])],
        opts: TopologyOptions,
    ) -> Result<Self> {
        let layer = |kernel, bias, beta, gamma| -> Result<BaseLayerWeights<'_>> {
            Ok(BaseLayerWeights {
                conv: ConvWeights {
                    kernel: lookup(tables, kernel)?,
                    bias: lookup(tables, bias)?,
                },
                igdn: Some(IgdnWeights {
                    beta: lookup(tables, beta)?,
                    gamma: lookup(tables, gamma)?,
                }),
            })
        };
        let layers = [
            layer("B.10", "B.11", "B.12", "B.13")?,
            layer("B.14", "B.15", "B.16", "B.17")?,
            layer("B.18", "B.19", "B.20", "B.21")?,
            BaseLayerWeights {
                conv: ConvWeights {
                    kernel: lookup(tables, "B.22")?,
                    bias: lookup(tables, "B.23")?,
                },
                igdn: None,
            },
        ];
        Self::from_weights_with_options(layers, opts)
    }

    pub fn forward(&self, input: &FeatureMap) -> Result<FeatureMap> {
        check_shape("base decoder input", input, Self::IN_CHANNELS, Self::IN_LEN)?;
        let out = self.net.forward(input)?;
        debug_assert_eq!((out.channels, out.len), (Self::OUT_CHANNELS, Self::OUT_LEN));
        Ok(out)
    }
}

fn check_shape(field: &'static str, input: &FeatureMap, channels: usize, len: usize) -> Result<()> {
    if input.channels != channels || input.len != len {
        return Err(Error::ShapeMismatch {
            field,
            expected_channels: channels,
            expected_len: len,
            actual_channels: input.channels,
            actual_len: input.len,
        });
    }
    Ok(())
}

/// One appendix B NN weight table and where it plugs in.
/// `shape` is written in the settled [`WeightLayout::KOutIn`]
/// print order for kernels (`[k, out, in]`), `[out, in]` for gamma.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TableSpec {
    pub table: &'static str,
    pub network: &'static str,
    pub layer: usize,
    pub kind: &'static str,
    pub shape: &'static [usize],
    pub count: usize,
}

const fn spec(
    table: &'static str,
    network: &'static str,
    layer: usize,
    kind: &'static str,
    shape: &'static [usize],
    count: usize,
) -> TableSpec {
    TableSpec {
        table,
        network,
        layer,
        kind,
        shape,
        count,
    }
}

/// Context-decoder tables B.2–B.7: 3 × (768 + 16) = 2352 values.
/// Counts cross-checked against `data/appendix_b/inventory.json`.
pub const CONTEXT_TABLES: &[TableSpec] = &[
    spec("B.2", "context", 1, "kernel", &[3, 16, 16], 768),
    spec("B.3", "context", 1, "bias", &[16], 16),
    spec("B.4", "context", 2, "kernel", &[3, 16, 16], 768),
    spec("B.5", "context", 2, "bias", &[16], 16),
    spec("B.6", "context", 3, "kernel", &[3, 16, 16], 768),
    spec("B.7", "context", 3, "bias", &[16], 16),
];

/// Base-decoder tables B.10–B.23: 963 values.
/// (B.8 is the 64-value std-dev table for codebook selection and
/// B.9 the range-coder tables — neither belongs to this module.)
/// Counts cross-checked against `data/appendix_b/inventory.json`.
pub const BASE_TABLES: &[TableSpec] = &[
    spec("B.10", "base", 1, "kernel", &[5, 8, 16], 640),
    spec("B.11", "base", 1, "bias", &[8], 8),
    spec("B.12", "base", 1, "igdn beta", &[8], 8),
    spec("B.13", "base", 1, "igdn gamma", &[8, 8], 64),
    spec("B.14", "base", 2, "kernel", &[5, 4, 8], 160),
    spec("B.15", "base", 2, "bias", &[4], 4),
    spec("B.16", "base", 2, "igdn beta", &[4], 4),
    spec("B.17", "base", 2, "igdn gamma", &[4, 4], 16),
    spec("B.18", "base", 3, "kernel", &[5, 2, 4], 40),
    spec("B.19", "base", 3, "bias", &[2], 2),
    spec("B.20", "base", 3, "igdn beta", &[2], 2),
    spec("B.21", "base", 3, "igdn gamma", &[2, 2], 4),
    spec("B.22", "base", 4, "kernel", &[5, 1, 2], 10),
    spec("B.23", "base", 4, "bias", &[1], 1),
];

/// All 20 decoder NN tables (B.2–B.7 + B.10–B.23), 3315 values.
pub const DECODE_TABLES: &[TableSpec] = &[
    spec("B.2", "context", 1, "kernel", &[3, 16, 16], 768),
    spec("B.3", "context", 1, "bias", &[16], 16),
    spec("B.4", "context", 2, "kernel", &[3, 16, 16], 768),
    spec("B.5", "context", 2, "bias", &[16], 16),
    spec("B.6", "context", 3, "kernel", &[3, 16, 16], 768),
    spec("B.7", "context", 3, "bias", &[16], 16),
    spec("B.10", "base", 1, "kernel", &[5, 8, 16], 640),
    spec("B.11", "base", 1, "bias", &[8], 8),
    spec("B.12", "base", 1, "igdn beta", &[8], 8),
    spec("B.13", "base", 1, "igdn gamma", &[8, 8], 64),
    spec("B.14", "base", 2, "kernel", &[5, 4, 8], 160),
    spec("B.15", "base", 2, "bias", &[4], 4),
    spec("B.16", "base", 2, "igdn beta", &[4], 4),
    spec("B.17", "base", 2, "igdn gamma", &[4, 4], 16),
    spec("B.18", "base", 3, "kernel", &[5, 2, 4], 40),
    spec("B.19", "base", 3, "bias", &[2], 2),
    spec("B.20", "base", 3, "igdn beta", &[2], 2),
    spec("B.21", "base", 3, "igdn gamma", &[2, 2], 4),
    spec("B.22", "base", 4, "kernel", &[5, 1, 2], 10),
    spec("B.23", "base", 4, "bias", &[1], 1),
];

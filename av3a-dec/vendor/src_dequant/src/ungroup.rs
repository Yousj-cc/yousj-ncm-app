//! Spectrum inverse grouping for short-window frames.
//!
//! Standard references (T/AI 109.3-2023): §7.4 (syntax, semantics,
//! decoding process), appendix D.2.2 figure D.9 (frequency-major
//! interleaving), appendix D.4.2 (encoder grouping). See `SPEC.md` §4.
//!
//! Layout recap: a short-window frame is 8 sub-blocks of 128 MDCT
//! coefficients. The encoder optionally splits the sub-blocks into a
//! transient group (`groupIndicator == 0`) and an other group (`== 1`),
//! orders transient sub-blocks first, and interleaves each group by
//! frequency bin: `group_seq[k * m + j] = block[group_blocks[j]][k]`
//! where `m` is the group's sub-block count and `k` the bin index.
//! Inverse grouping undoes the within-group interleaving and restores
//! temporal sub-block order. Block count and block length are parameters
//! so the same code covers the standard geometry (8 x 128) and tests.

use crate::{Error, Result};

/// Standard short-window geometry: 8 sub-blocks of 128 coefficients.
pub const SHORT_BLOCKS: usize = 8;
pub const SHORT_BLOCK_LEN: usize = 128;

/// Grouping side information for one channel/frame (§7.4.1–§7.4.2).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct GroupInfo {
    /// 1 or 2.
    pub num_groups: u8,
    /// Per sub-block group flag: `false` (0) = transient group,
    /// `true` (1) = other group. Only meaningful when `num_groups == 2`;
    /// all-`false` when `num_groups == 1` per the syntax table.
    pub indicator: [bool; SHORT_BLOCKS],
}

impl GroupInfo {
    /// No grouping (long window, or short window with one group).
    pub fn single() -> Self {
        GroupInfo {
            num_groups: 1,
            indicator: [false; SHORT_BLOCKS],
        }
    }

    /// Two groups from the 8 indicator bits. Rejects the all-same case:
    /// the encoder collapses that to one group (appendix D.4.2), so a
    /// two-group claim with an empty group is inconsistent side info.
    pub fn two_groups(indicator: [bool; SHORT_BLOCKS]) -> Result<Self> {
        let info = GroupInfo {
            num_groups: 2,
            indicator,
        };
        info.validate()?;
        Ok(info)
    }

    pub fn validate(&self) -> Result<()> {
        match self.num_groups {
            1 => Ok(()),
            2 => {
                let transient = self.transient_blocks().len();
                if transient == 0 || transient == SHORT_BLOCKS {
                    Err(Error::InvalidGrouping)
                } else {
                    Ok(())
                }
            }
            _ => Err(Error::InvalidGrouping),
        }
    }

    /// Sub-block indices in the transient group, temporal order.
    pub fn transient_blocks(&self) -> Vec<usize> {
        (0..SHORT_BLOCKS).filter(|&b| !self.indicator[b]).collect()
    }

    /// Sub-block indices in the other group, temporal order.
    pub fn other_blocks(&self) -> Vec<usize> {
        (0..SHORT_BLOCKS).filter(|&b| self.indicator[b]).collect()
    }

    /// Sub-block order in the grouped sequence: transient group first,
    /// then other group, each in temporal order (§7.4.3 example:
    /// indicator `[1,1,1,0,0,0,1,1]` -> blocks `[3,4,5,0,1,2,6,7]`,
    /// 0-based).
    pub fn grouped_order(&self) -> Vec<usize> {
        let mut order = self.transient_blocks();
        order.extend(self.other_blocks());
        order
    }
}

fn check_geometry(len: usize, blocks: usize, block_len: usize) -> Result<()> {
    if blocks == 0 || block_len == 0 {
        return Err(Error::InvalidParameter {
            field: "block geometry",
        });
    }
    if len != blocks * block_len {
        return Err(Error::LengthMismatch {
            expected: blocks * block_len,
            actual: len,
        });
    }
    Ok(())
}

/// Interleave sub-blocks by frequency bin (encoder direction, figure
/// D.9): `out[k * blocks + b] = input[b * block_len + k]`.
/// Input is block-major (temporal), output is bin-major.
pub fn interleave_blocks(
    input: &[f32],
    blocks: usize,
    block_len: usize,
    out: &mut [f32],
) -> Result<()> {
    check_geometry(input.len(), blocks, block_len)?;
    check_geometry(out.len(), blocks, block_len)?;
    for b in 0..blocks {
        for k in 0..block_len {
            out[k * blocks + b] = input[b * block_len + k];
        }
    }
    Ok(())
}

/// Inverse of [`interleave_blocks`]: bin-major input back to block-major.
/// This is also the post-synthesis deinterleave step (§7.8) for
/// single-group short-window frames.
pub fn deinterleave_blocks(
    input: &[f32],
    blocks: usize,
    block_len: usize,
    out: &mut [f32],
) -> Result<()> {
    check_geometry(input.len(), blocks, block_len)?;
    check_geometry(out.len(), blocks, block_len)?;
    for b in 0..blocks {
        for k in 0..block_len {
            out[b * block_len + k] = input[k * blocks + b];
        }
    }
    Ok(())
}

/// Build the inverse-grouping permutation for a frame: `out[i] =
/// input[perm[i]]` turns the grouped, within-group-interleaved sequence
/// into temporal block-major order. Exposed so callers can cache or
/// replace the permutation (injectable parameter).
pub fn ungroup_permutation(info: &GroupInfo, block_len: usize) -> Result<Vec<usize>> {
    info.validate()?;
    if block_len == 0 {
        return Err(Error::InvalidParameter { field: "block_len" });
    }
    let total = SHORT_BLOCKS * block_len;
    let mut perm = vec![0usize; total];
    if info.num_groups == 1 {
        // Identity: inverse grouping is a no-op for a single group.
        // (The bin-major deinterleave, if wanted, is a separate step.)
        for (i, p) in perm.iter_mut().enumerate() {
            *p = i;
        }
        return Ok(perm);
    }
    // Group segments in the input: transient segment first.
    let groups = group_lists(info);
    let mut segment_start = 0usize;
    for (group, m) in &groups {
        let m = *m;
        for (j, &block) in group[..m].iter().enumerate() {
            for k in 0..block_len {
                // Grouped input position of (block, bin k):
                // segment_start + k * m + j. Temporal output position:
                // block * block_len + k.
                perm[block * block_len + k] = segment_start + k * m + j;
            }
        }
        segment_start += m * block_len;
    }
    Ok(perm)
}

/// Apply a caller-supplied permutation: `out[i] = input[perm[i]]`,
/// validating that `perm` is a bijection on `0..input.len()`.
pub fn apply_permutation(input: &[f32], perm: &[usize], out: &mut [f32]) -> Result<()> {
    if perm.len() != input.len() || out.len() != input.len() {
        return Err(Error::LengthMismatch {
            expected: input.len(),
            actual: perm.len().max(out.len()),
        });
    }
    let mut seen = vec![false; input.len()];
    for &p in perm {
        if p >= input.len() || seen[p] {
            return Err(Error::InvalidPermutation);
        }
        seen[p] = true;
    }
    for (dst, &p) in out.iter_mut().zip(perm.iter()) {
        *dst = input[p];
    }
    Ok(())
}

/// Transient/other sub-block lists on the stack (hot path, no allocation).
fn group_lists(info: &GroupInfo) -> [([usize; SHORT_BLOCKS], usize); 2] {
    let mut lists = [([0usize; SHORT_BLOCKS], 0usize); 2];
    for (block, &is_other) in info.indicator.iter().enumerate() {
        let slot = &mut lists[is_other as usize];
        slot.0[slot.1] = block;
        slot.1 += 1;
    }
    lists
}

/// Inverse grouping (§7.4.3): grouped within-group-interleaved spectrum
/// -> temporal block-major spectrum. Single group is a plain copy.
pub fn ungroup_into(
    input: &[f32],
    info: &GroupInfo,
    block_len: usize,
    out: &mut [f32],
) -> Result<()> {
    check_geometry(input.len(), SHORT_BLOCKS, block_len)?;
    check_geometry(out.len(), SHORT_BLOCKS, block_len)?;
    info.validate()?;
    if info.num_groups == 1 {
        out.copy_from_slice(input);
        return Ok(());
    }
    // Direct scatter, no allocation on the hot path.
    let groups = group_lists(info);
    let mut segment_start = 0usize;
    for (group, m) in &groups {
        let m = *m;
        for (j, &block) in group[..m].iter().enumerate() {
            for k in 0..block_len {
                out[block * block_len + k] = input[segment_start + k * m + j];
            }
        }
        segment_start += m * block_len;
    }
    Ok(())
}

/// Encoder-direction grouping (appendix D.4.2), provided for round-trip
/// verification and testing: temporal block-major spectrum -> grouped
/// within-group-interleaved sequence. Single group is a plain copy
/// (the encoder's separate whole-frame interleave is
/// [`interleave_blocks`]).
pub fn group_into(
    input: &[f32],
    info: &GroupInfo,
    block_len: usize,
    out: &mut [f32],
) -> Result<()> {
    check_geometry(input.len(), SHORT_BLOCKS, block_len)?;
    check_geometry(out.len(), SHORT_BLOCKS, block_len)?;
    info.validate()?;
    if info.num_groups == 1 {
        out.copy_from_slice(input);
        return Ok(());
    }
    let groups = group_lists(info);
    let mut segment_start = 0usize;
    for (group, m) in &groups {
        let m = *m;
        for (j, &block) in group[..m].iter().enumerate() {
            for k in 0..block_len {
                out[segment_start + k * m + j] = input[block * block_len + k];
            }
        }
        segment_start += m * block_len;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Spectrum where every coefficient encodes its origin:
    /// value = block * 1000 + bin. Makes any permutation error visible.
    fn tagged(block_len: usize) -> Vec<f32> {
        (0..SHORT_BLOCKS * block_len)
            .map(|i| (i / block_len) as f32 * 1000.0 + (i % block_len) as f32)
            .collect()
    }

    #[test]
    fn grouped_order_matches_standard_examples() {
        // §7.4.3: indicator [1,1,1,0,0,0,1,1] -> grouped [4,5,6,1,2,3,7,8]
        // (1-based), i.e. 0-based [3,4,5,0,1,2,6,7].
        let info =
            GroupInfo::two_groups([true, true, true, false, false, false, true, true]).unwrap();
        assert_eq!(info.grouped_order(), vec![3, 4, 5, 0, 1, 2, 6, 7]);
        // D.4.2: indicator [1,0,0,0,1,1,0,0] -> grouped [2,3,4,7,8,1,5,6]
        // (1-based), i.e. 0-based [1,2,3,6,7,0,4,5].
        let info =
            GroupInfo::two_groups([true, false, false, false, true, true, false, false]).unwrap();
        assert_eq!(info.grouped_order(), vec![1, 2, 3, 6, 7, 0, 4, 5]);
    }

    // Hand-computed with block_len = 2 and the §7.4.3 indicator.
    // Temporal blocks (value = block*10 + bin):
    //   b0:[0,1] b1:[10,11] b2:[20,21] b3:[30,31]
    //   b4:[40,41] b5:[50,51] b6:[60,61] b7:[70,71]
    // Transient group = b3,b4,b5 interleaved by bin:
    //   bin0: 30,40,50   bin1: 31,41,51
    // Other group = b0,b1,b2,b6,b7 interleaved by bin:
    //   bin0: 0,10,20,60,70   bin1: 1,11,21,61,71
    // Grouped sequence = [30,40,50,31,41,51, 0,10,20,60,70,1,11,21,61,71]
    #[test]
    fn ungroup_hand_computed() {
        let info =
            GroupInfo::two_groups([true, true, true, false, false, false, true, true]).unwrap();
        let grouped = [
            30.0, 40.0, 50.0, 31.0, 41.0, 51.0, // transient segment
            0.0, 10.0, 20.0, 60.0, 70.0, 1.0, 11.0, 21.0, 61.0, 71.0, // other
        ];
        let mut out = [0.0f32; 16];
        ungroup_into(&grouped, &info, 2, &mut out).unwrap();
        assert_eq!(
            out,
            [
                0.0, 1.0, 10.0, 11.0, 20.0, 21.0, 30.0, 31.0, 40.0, 41.0, 50.0, 51.0, 60.0, 61.0,
                70.0, 71.0
            ]
        );
        // And grouping the temporal spectrum reproduces the grouped one.
        let mut regrouped = [0.0f32; 16];
        group_into(&out, &info, 2, &mut regrouped).unwrap();
        assert_eq!(regrouped, grouped);
    }

    #[test]
    fn group_ungroup_round_trip_all_patterns() {
        // Every non-trivial indicator pattern (254 of them), standard
        // geometry 8 x 128: group then ungroup must be the identity,
        // and ungroup then group must be the identity.
        let temporal = tagged(SHORT_BLOCK_LEN);
        for bits in 1u16..255 {
            let mut indicator = [false; SHORT_BLOCKS];
            for (i, flag) in indicator.iter_mut().enumerate() {
                *flag = (bits >> i) & 1 == 1;
            }
            let info = GroupInfo::two_groups(indicator).unwrap();
            let mut grouped = vec![0.0f32; temporal.len()];
            let mut back = vec![0.0f32; temporal.len()];
            group_into(&temporal, &info, SHORT_BLOCK_LEN, &mut grouped).unwrap();
            ungroup_into(&grouped, &info, SHORT_BLOCK_LEN, &mut back).unwrap();
            assert_eq!(back, temporal, "round trip failed for bits {bits:08b}");
            // Permutation form agrees with the direct form.
            let perm = ungroup_permutation(&info, SHORT_BLOCK_LEN).unwrap();
            let mut via_perm = vec![0.0f32; temporal.len()];
            apply_permutation(&grouped, &perm, &mut via_perm).unwrap();
            assert_eq!(via_perm, temporal, "permutation mismatch {bits:08b}");
        }
    }

    #[test]
    fn ungroup_is_a_pure_permutation() {
        // Multiset preservation: sorted output equals sorted input.
        let info =
            GroupInfo::two_groups([false, true, false, true, true, false, true, false]).unwrap();
        let input: Vec<f32> = (0..SHORT_BLOCKS * SHORT_BLOCK_LEN)
            .map(|i| ((i * 37) % 101) as f32 - 50.0)
            .collect();
        let mut out = vec![0.0f32; input.len()];
        ungroup_into(&input, &info, SHORT_BLOCK_LEN, &mut out).unwrap();
        let mut a = input.clone();
        let mut b = out.clone();
        a.sort_by(|x, y| x.partial_cmp(y).unwrap());
        b.sort_by(|x, y| x.partial_cmp(y).unwrap());
        assert_eq!(a, b);
    }

    #[test]
    fn single_group_is_identity() {
        let info = GroupInfo::single();
        let input = tagged(SHORT_BLOCK_LEN);
        let mut out = vec![0.0f32; input.len()];
        ungroup_into(&input, &info, SHORT_BLOCK_LEN, &mut out).unwrap();
        assert_eq!(out, input);
        let perm = ungroup_permutation(&info, SHORT_BLOCK_LEN).unwrap();
        assert!(perm.iter().enumerate().all(|(i, &p)| i == p));
    }

    // Hand-computed interleave (figure D.9 order), 8 blocks x 2 bins,
    // value = block*10 + bin:
    //   bin0 across blocks: 0,10,20,30,40,50,60,70
    //   bin1 across blocks: 1,11,21,31,41,51,61,71
    #[test]
    fn interleave_deinterleave_hand_computed() {
        let temporal: Vec<f32> = (0..8)
            .flat_map(|b| [b as f32 * 10.0, b as f32 * 10.0 + 1.0])
            .collect();
        let mut interleaved = [0.0f32; 16];
        interleave_blocks(&temporal, 8, 2, &mut interleaved).unwrap();
        assert_eq!(
            interleaved,
            [
                0.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 1.0, 11.0, 21.0, 31.0, 41.0, 51.0,
                61.0, 71.0
            ]
        );
        let mut back = [0.0f32; 16];
        deinterleave_blocks(&interleaved, 8, 2, &mut back).unwrap();
        assert_eq!(&back[..], &temporal[..]);
    }

    #[test]
    fn invalid_grouping_rejected() {
        assert!(GroupInfo::two_groups([false; 8]).is_err());
        assert!(GroupInfo::two_groups([true; 8]).is_err());
        let bad = GroupInfo {
            num_groups: 3,
            indicator: [false; 8],
        };
        let input = tagged(2);
        let mut out = vec![0.0f32; input.len()];
        assert!(ungroup_into(&input, &bad, 2, &mut out).is_err());
    }

    #[test]
    fn geometry_and_permutation_validation() {
        let info = GroupInfo::single();
        let mut out = [0.0f32; 15];
        assert!(ungroup_into(&[0.0; 16], &info, 2, &mut out).is_err());
        assert!(ungroup_into(&[0.0; 16], &info, 0, &mut [0.0; 16]).is_err());
        // Duplicate entry -> not a bijection.
        assert!(matches!(
            apply_permutation(&[1.0, 2.0], &[0, 0], &mut [0.0, 0.0]),
            Err(Error::InvalidPermutation)
        ));
        assert!(apply_permutation(&[1.0, 2.0], &[0, 2], &mut [0.0, 0.0]).is_err());
    }
}

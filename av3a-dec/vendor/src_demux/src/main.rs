//! `av3a-demux-stats <file.av3a>`: demux a raw AATF elementary stream
//! and print frame / header-field statistics. Used to validate the
//! parser against real files; not part of the decoder proper.

use std::collections::BTreeMap;
use std::process::ExitCode;

use av3a_demux::FrameIter;

fn bump(map: &mut BTreeMap<String, usize>, key: String) {
    *map.entry(key).or_insert(0) += 1;
}

fn print_map(title: &str, map: &BTreeMap<String, usize>) {
    let parts: Vec<String> = map.iter().map(|(k, v)| format!("{k} x{v}")).collect();
    println!("{title}: {}", parts.join(", "));
}

fn main() -> ExitCode {
    let path = match std::env::args().nth(1) {
        Some(p) => p,
        None => {
            eprintln!("usage: av3a-demux-stats <file.av3a>");
            return ExitCode::from(2);
        }
    };
    let data = match std::fs::read(&path) {
        Ok(d) => d,
        Err(e) => {
            eprintln!("cannot read {path}: {e}");
            return ExitCode::FAILURE;
        }
    };
    println!("file: {path} ({} bytes)", data.len());

    let mut frames = 0usize;
    let mut payload_bytes = 0usize;
    let mut anomaly_frames = 0usize;
    let mut errors: Vec<String> = Vec::new();
    let mut frame_lens = BTreeMap::new();
    let mut codec_ids = BTreeMap::new();
    let mut nn_types = BTreeMap::new();
    let mut profiles = BTreeMap::new();
    let mut sf_indices = BTreeMap::new();
    let mut rates = BTreeMap::new();
    let mut chan_indices = BTreeMap::new();
    let mut layouts = BTreeMap::new();
    let mut channels = BTreeMap::new();
    let mut resolutions = BTreeMap::new();
    let mut bitrate_indices = BTreeMap::new();
    let mut bitrates = BTreeMap::new();
    let mut header_bits = BTreeMap::new();
    let mut payload_offsets = BTreeMap::new();
    let mut aatf_crc_distinct = std::collections::BTreeSet::new();
    let mut frame_crc_distinct = std::collections::BTreeSet::new();
    let mut first_header = None;
    let mut last_offset = 0usize;

    for item in FrameIter::new(&data) {
        match item {
            Ok(frame) => {
                frames += 1;
                last_offset = frame.offset;
                payload_bytes += frame.payload.len();
                let h = &frame.header;
                if first_header.is_none() {
                    first_header = Some(format!("{h:?}"));
                }
                if !h.anomalies().is_empty() {
                    anomaly_frames += 1;
                }
                bump(&mut frame_lens, frame.len().to_string());
                bump(&mut codec_ids, h.audio_codec_id.to_string());
                bump(&mut nn_types, format!("{:?}", h.nn_type));
                bump(&mut profiles, h.coding_profile.to_string());
                bump(
                    &mut sf_indices,
                    format!("{:#x}", h.sampling_frequency_index),
                );
                bump(&mut rates, format!("{:?}", h.sampling_frequency_hz));
                bump(&mut chan_indices, format!("{:?}", h.channel_number_index));
                bump(&mut layouts, format!("{:?}", h.channel_layout));
                bump(&mut channels, format!("{:?}", h.channel_number));
                bump(&mut resolutions, h.resolution.to_string());
                bump(&mut bitrate_indices, format!("{:?}", h.bitrate_index));
                bump(&mut bitrates, format!("{:?}", h.bitrate_kbps));
                bump(&mut header_bits, h.header_bits.to_string());
                bump(&mut payload_offsets, h.payload_byte_offset.to_string());
                aatf_crc_distinct.insert(h.aatf_crc_check);
                if let Some(crc) = h.frame_crc_check {
                    frame_crc_distinct.insert(crc);
                }
            }
            Err(e) => errors.push(e.to_string()),
        }
    }

    println!("frames parsed: {frames}");
    println!("payload bytes: {payload_bytes}");
    println!("last frame offset: {last_offset}");
    println!("frames with header anomalies: {anomaly_frames}");
    println!("errors: {}", errors.len());
    for e in &errors {
        println!("  error: {e}");
    }
    print_map("frame_len", &frame_lens);
    print_map("audio_codec_id", &codec_ids);
    print_map("nn_type", &nn_types);
    print_map("coding_profile", &profiles);
    print_map("sampling_frequency_index", &sf_indices);
    print_map("sampling_frequency_hz", &rates);
    print_map("channel_number_index", &chan_indices);
    print_map("channel_layout", &layouts);
    print_map("channel_number", &channels);
    print_map("resolution", &resolutions);
    print_map("bitrate_index", &bitrate_indices);
    print_map("bitrate_kbps", &bitrates);
    print_map("header_bits", &header_bits);
    print_map("payload_byte_offset", &payload_offsets);
    println!(
        "aatf_crc_check distinct values: {}",
        aatf_crc_distinct.len()
    );
    println!(
        "frame_crc_check distinct values: {}",
        frame_crc_distinct.len()
    );
    if let Some(h) = first_header {
        println!("first header: {h}");
    }

    if errors.is_empty() && frames > 0 {
        ExitCode::SUCCESS
    } else {
        ExitCode::FAILURE
    }
}

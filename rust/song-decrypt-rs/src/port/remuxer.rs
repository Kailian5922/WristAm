//! Fragmented MP4 (fMP4) to standard seekable MP4 remuxer.

use std::collections::HashMap;

use super::mp4::{
    self, Mp4Box, find_box, i32_be, make_box, make_full_box, put_u32_be, u32_be, u64_be,
};

#[derive(Clone, Copy)]
struct Sample {
    size: usize,
    duration: i32,
    offset: usize,
}

struct Track {
    id: i32,
    timescale: i32,
    tkhd: Vec<u8>,
    mdhd: Vec<u8>,
    hdlr: Option<Vec<u8>>,
    media_header: Option<Vec<u8>>,
    dinf: Option<Vec<u8>>,
    stsd: Option<Vec<u8>>,
    keep_stbl: Vec<Vec<u8>>,
    samples: Vec<Sample>,
    chunk_counts: Vec<usize>,
}

fn is_rebuilt_stbl(t: &[u8; 4]) -> bool {
    matches!(t, b"stts" | b"stsc" | b"stsz" | b"stco" | b"co64")
}

pub(crate) fn remux(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() < 64 {
        return None;
    }
    let top = mp4::boxes(data, 0, data.len());
    let ftyp = top.iter().find(|b| &b.box_type == b"ftyp")?;
    let moov = top.iter().find(|b| &b.box_type == b"moov")?;
    if !top.iter().any(|b| &b.box_type == b"moof") {
        return None;
    }

    let mvhd = find_box(data, b"mvhd", moov.body_start, moov.body_end)?;
    let movie_timescale = read_timescale(data, &mvhd);
    if movie_timescale <= 0 {
        return None;
    }

    let trak_boxes: Vec<Mp4Box> = mp4::boxes(data, moov.body_start, moov.body_end)
        .into_iter()
        .filter(|b| &b.box_type == b"trak")
        .collect();
    if trak_boxes.is_empty() {
        return None;
    }

    let mut tracks = Vec::with_capacity(trak_boxes.len());
    for trak in trak_boxes {
        let tkhd = find_box(data, b"tkhd", trak.body_start, trak.body_end)?;
        let track_id = read_track_id(data, &tkhd);
        if track_id <= 0 {
            return None;
        }
        let mdia = find_box(data, b"mdia", trak.body_start, trak.body_end)?;
        let mdhd = find_box(data, b"mdhd", mdia.body_start, mdia.body_end)?;
        let minf = find_box(data, b"minf", mdia.body_start, mdia.body_end)?;
        let stbl = find_box(data, b"stbl", minf.body_start, minf.body_end)?;

        let timescale = read_timescale(data, &mdhd);
        if timescale <= 0 {
            return None;
        }
        let hdlr = find_box(data, b"hdlr", mdia.body_start, mdia.body_end)
            .map(|b| data[b.start..b.body_end].to_vec());
        let mut media_header = None;
        for mh in [b"smhd", b"vmhd", b"nmhd", b"gmhd"] {
            if let Some(b) = find_box(data, mh, minf.body_start, minf.body_end) {
                media_header = Some(data[b.start..b.body_end].to_vec());
            }
        }
        let dinf = find_box(data, b"dinf", minf.body_start, minf.body_end)
            .map(|b| data[b.start..b.body_end].to_vec());
        let stsd = find_box(data, b"stsd", stbl.body_start, stbl.body_end)
            .map(|b| data[b.start..b.body_end].to_vec());

        let mut keep_stbl = Vec::new();
        for b in mp4::boxes(data, stbl.body_start, stbl.body_end) {
            if &b.box_type == b"stsd" || is_rebuilt_stbl(&b.box_type) {
                continue;
            }
            keep_stbl.push(data[b.start..b.body_end].to_vec());
        }

        tracks.push(Track {
            id: track_id,
            timescale,
            tkhd: data[tkhd.start..tkhd.body_end].to_vec(),
            mdhd: data[mdhd.start..mdhd.body_end].to_vec(),
            hdlr,
            media_header,
            dinf,
            stsd,
            keep_stbl,
            samples: Vec::with_capacity(1024),
            chunk_counts: Vec::with_capacity(64),
        });
    }

    let mut trex_defaults: HashMap<i32, (i32, i32)> = HashMap::new();
    if let Some(mvex) = find_box(data, b"mvex", moov.body_start, moov.body_end) {
        for trex in mp4::boxes(data, mvex.body_start, mvex.body_end) {
            if &trex.box_type != b"trex" || trex.body_start.saturating_add(20) > trex.body_end {
                continue;
            }
            let tid = u32_be(data, trex.body_start + 4)? as i32;
            let dur = u32_be(data, trex.body_start + 12)? as i32;
            let size = u32_be(data, trex.body_start + 16)? as i32;
            trex_defaults.insert(tid, (dur, size));
        }
    }

    let mut moof_count = 0usize;
    for (i, b) in top.iter().enumerate() {
        if &b.box_type != b"moof" {
            continue;
        }
        let mdat = top.get(i + 1).filter(|n| &n.box_type == b"mdat");
        if !collect_fragment(data, b, mdat, &mut tracks, &trex_defaults) {
            return None;
        }
        moof_count += 1;
    }
    if moof_count == 0 || tracks.iter().any(|t| t.samples.is_empty()) {
        return None;
    }

    let mut cursor = 0usize;
    let mut chunk_offsets: Vec<Vec<usize>> = Vec::with_capacity(tracks.len());
    for t in &tracks {
        let mut offs = Vec::with_capacity(t.chunk_counts.len());
        let mut idx = 0usize;
        for &count in &t.chunk_counts {
            offs.push(cursor);
            for _ in 0..count {
                cursor = cursor.checked_add(t.samples[idx].size)?;
                idx += 1;
            }
        }
        chunk_offsets.push(offs);
    }
    let mdat_payload = cursor;
    let ftyp_out = &data[ftyp.start..ftyp.body_end];

    let mut media_durations = Vec::with_capacity(tracks.len());
    let mut movie_durations = Vec::with_capacity(tracks.len());
    let mut max_movie_duration = 0i64;
    for t in &tracks {
        let md: i64 = t.samples.iter().map(|s| i64::from(s.duration)).sum();
        if md <= 0 {
            return None;
        }
        let mv = md
            .wrapping_mul(i64::from(movie_timescale))
            .checked_div(i64::from(t.timescale))?;
        media_durations.push(md);
        movie_durations.push(mv);
        if mv > max_movie_duration {
            max_movie_duration = mv;
        }
    }

    let build_moov = |mdat_absolute: usize| -> Vec<u8> {
        let mut moov_body = patch_mvhd_duration(data, &mvhd, max_movie_duration);
        for (ti, t) in tracks.iter().enumerate() {
            let abs: Vec<u32> = chunk_offsets[ti]
                .iter()
                .map(|&rel| (rel + mdat_absolute) as u32)
                .collect();

            let mut stbl_body = Vec::new();
            if let Some(stsd) = &t.stsd {
                stbl_body.extend_from_slice(stsd);
            }
            for k in &t.keep_stbl {
                stbl_body.extend_from_slice(k);
            }
            stbl_body.extend_from_slice(&make_stts(&t.samples));
            stbl_body.extend_from_slice(&make_stsc(&t.chunk_counts));
            stbl_body.extend_from_slice(&make_stsz(&t.samples));
            stbl_body.extend_from_slice(&make_stco(&abs));
            let stbl = make_box(b"stbl", &stbl_body);

            let mut minf_body = Vec::new();
            if let Some(mh) = &t.media_header {
                minf_body.extend_from_slice(mh);
            }
            if let Some(dinf) = &t.dinf {
                minf_body.extend_from_slice(dinf);
            }
            minf_body.extend_from_slice(&stbl);
            let minf = make_box(b"minf", &minf_body);

            let mut mdia_body = patch_duration(&t.mdhd, media_durations[ti]);
            if let Some(hdlr) = &t.hdlr {
                mdia_body.extend_from_slice(hdlr);
            }
            mdia_body.extend_from_slice(&minf);
            let mdia = make_box(b"mdia", &mdia_body);

            let mut trak_body = patch_duration(&t.tkhd, movie_durations[ti]);
            trak_body.extend_from_slice(&mdia);
            moov_body.extend_from_slice(&make_box(b"trak", &trak_body));
        }
        make_box(b"moov", &moov_body)
    };

    let probe_moov = build_moov(0);
    let mdat_absolute = ftyp_out.len() + probe_moov.len() + 8;
    let moov_out = build_moov(mdat_absolute);
    if moov_out.len() != probe_moov.len() {
        return None;
    }

    let mdat_total = 8usize.checked_add(mdat_payload)?;
    let mut out = Vec::with_capacity(ftyp_out.len() + moov_out.len() + mdat_total);
    out.extend_from_slice(ftyp_out);
    out.extend_from_slice(&moov_out);
    out.extend_from_slice(&(mdat_total as u32).to_be_bytes());
    out.extend_from_slice(b"mdat");
    let mdat_written_start = out.len();
    for t in &tracks {
        for s in &t.samples {
            out.extend_from_slice(&data[s.offset..s.offset + s.size]);
        }
    }
    if out.len() - mdat_written_start != mdat_payload {
        return None;
    }
    Some(out)
}

fn collect_fragment(
    data: &[u8],
    moof: &Mp4Box,
    mdat: Option<&Mp4Box>,
    tracks: &mut [Track],
    trex_defaults: &HashMap<i32, (i32, i32)>,
) -> bool {
    for traf in mp4::boxes(data, moof.body_start, moof.body_end) {
        if &traf.box_type != b"traf" {
            continue;
        }
        let Some(tfhd) = find_box(data, b"tfhd", traf.body_start, traf.body_end) else {
            return false;
        };
        if tfhd.body_start.saturating_add(8) > tfhd.body_end {
            return false;
        }
        let Some(t_flags_raw) = u32_be(data, tfhd.body_start) else {
            return false;
        };
        let t_flags = t_flags_raw & 0x00FF_FFFF;
        let Some(track_id_raw) = u32_be(data, tfhd.body_start + 4) else {
            return false;
        };
        let track_id = track_id_raw as i32;
        let Some(track_idx) = tracks.iter().position(|t| t.id == track_id) else {
            return false;
        };

        let mut p = tfhd.body_start + 8;
        let mut base_data_offset: i64 = -1;
        if t_flags & 0x0000_0001 != 0 {
            if p.saturating_add(8) > tfhd.body_end {
                return false;
            }
            let Some(v) = u64_be(data, p) else {
                return false;
            };
            base_data_offset = v as i64;
            p += 8;
        }
        if t_flags & 0x0000_0002 != 0 {
            if p.saturating_add(4) > tfhd.body_end {
                return false;
            }
            p += 4;
        }
        let (mut def_duration, mut def_size) =
            trex_defaults.get(&track_id).copied().unwrap_or((0, 0));
        if t_flags & 0x0000_0008 != 0 {
            if p.saturating_add(4) > tfhd.body_end {
                return false;
            }
            let Some(v) = u32_be(data, p) else {
                return false;
            };
            def_duration = v as i32;
            p += 4;
        }
        if t_flags & 0x0000_0010 != 0 {
            if p.saturating_add(4) > tfhd.body_end {
                return false;
            }
            let Some(v) = u32_be(data, p) else {
                return false;
            };
            def_size = v as i32;
            p += 4;
        }
        if t_flags & 0x0000_0020 != 0 && p.saturating_add(4) > tfhd.body_end {
            return false;
        }

        let base = if base_data_offset >= 0 {
            base_data_offset
        } else {
            moof.start as i64
        };
        let mut next_implicit_at: i64 = mdat.map_or(-1, |m| m.body_start as i64);

        let track = &mut tracks[track_idx];
        for trun in mp4::boxes(data, traf.body_start, traf.body_end) {
            if &trun.box_type != b"trun" {
                continue;
            }
            if trun.body_start.saturating_add(8) > trun.body_end {
                return false;
            }
            let Some(r_flags_raw) = u32_be(data, trun.body_start) else {
                return false;
            };
            let r_flags = r_flags_raw & 0x00FF_FFFF;
            let Some(count_u32) = u32_be(data, trun.body_start + 4) else {
                return false;
            };
            if count_u32 == 0 || count_u32 > 2_000_000 {
                continue;
            }
            let count = count_u32 as usize;
            let mut q = trun.body_start + 8;
            let mut data_offset: Option<i32> = None;
            if r_flags & 0x0000_0001 != 0 {
                if q.saturating_add(4) > trun.body_end {
                    return false;
                }
                let Some(v) = i32_be(data, q) else {
                    return false;
                };
                if v != i32::MIN {
                    data_offset = Some(v);
                }
                q += 4;
            }
            if r_flags & 0x0000_0004 != 0 {
                if q.saturating_add(4) > trun.body_end {
                    return false;
                }
                q += 4;
            }

            let at0_long = if let Some(d_off) = data_offset {
                base.wrapping_add(i64::from(d_off))
            } else {
                if next_implicit_at < 0 {
                    return false;
                }
                next_implicit_at
            };
            if at0_long < 0 || at0_long > data.len() as i64 {
                return false;
            }
            let mut at = at0_long as usize;
            let start_count = track.samples.len();

            for _ in 0..count {
                let mut dur = def_duration;
                let mut size = def_size;
                if r_flags & 0x0000_0100 != 0 {
                    if q.saturating_add(4) > trun.body_end {
                        return false;
                    }
                    let Some(v) = u32_be(data, q) else {
                        return false;
                    };
                    dur = v as i32;
                    q += 4;
                }
                if r_flags & 0x0000_0200 != 0 {
                    if q.saturating_add(4) > trun.body_end {
                        return false;
                    }
                    let Some(v) = u32_be(data, q) else {
                        return false;
                    };
                    size = v as i32;
                    q += 4;
                }
                if r_flags & 0x0000_0400 != 0 {
                    if q.saturating_add(4) > trun.body_end {
                        return false;
                    }
                    q += 4;
                }
                if r_flags & 0x0000_0800 != 0 {
                    if q.saturating_add(4) > trun.body_end {
                        return false;
                    }
                    q += 4;
                }
                if size <= 0 || (size as usize) > data.len() - at {
                    return false;
                }
                let size_u = size as usize;
                track.samples.push(Sample {
                    size: size_u,
                    duration: if dur > 0 { dur } else { 1024 },
                    offset: at,
                });
                at += size_u;
            }
            next_implicit_at = at as i64;
            if track.samples.len() == start_count {
                return false;
            }
            track.chunk_counts.push(track.samples.len() - start_count);
        }
    }
    true
}

fn make_stts(samples: &[Sample]) -> Vec<u8> {
    let mut entries: Vec<(u32, u32)> = Vec::with_capacity(64);
    if let Some(first) = samples.first() {
        let mut cur = first.duration;
        let mut n = 0u32;
        for s in samples {
            if s.duration == cur {
                n += 1;
            } else {
                entries.push((n, cur as u32));
                cur = s.duration;
                n = 1;
            }
        }
        entries.push((n, cur as u32));
    }
    let mut body = Vec::with_capacity(4 + entries.len() * 8);
    body.extend_from_slice(&(entries.len() as u32).to_be_bytes());
    for (cnt, dur) in entries {
        body.extend_from_slice(&cnt.to_be_bytes());
        body.extend_from_slice(&dur.to_be_bytes());
    }
    make_full_box(b"stts", 0, 0, &body)
}

fn make_stsc(chunk_counts: &[usize]) -> Vec<u8> {
    let mut entries: Vec<(u32, u32, u32)> = Vec::with_capacity(64);
    let mut i = 0usize;
    while i < chunk_counts.len() {
        let c = chunk_counts[i];
        let mut j = i;
        while j < chunk_counts.len() && chunk_counts[j] == c {
            j += 1;
        }
        entries.push(((i + 1) as u32, c as u32, 1));
        i = j;
    }
    if entries.is_empty() {
        entries.push((1, 1, 1));
    }
    let mut body = Vec::with_capacity(4 + entries.len() * 12);
    body.extend_from_slice(&(entries.len() as u32).to_be_bytes());
    for (first, count, desc) in entries {
        body.extend_from_slice(&first.to_be_bytes());
        body.extend_from_slice(&count.to_be_bytes());
        body.extend_from_slice(&desc.to_be_bytes());
    }
    make_full_box(b"stsc", 0, 0, &body)
}

fn make_stsz(samples: &[Sample]) -> Vec<u8> {
    let mut body = Vec::with_capacity(8 + samples.len() * 4);
    body.extend_from_slice(&0u32.to_be_bytes());
    body.extend_from_slice(&(samples.len() as u32).to_be_bytes());
    for s in samples {
        body.extend_from_slice(&(s.size as u32).to_be_bytes());
    }
    make_full_box(b"stsz", 0, 0, &body)
}

fn make_stco(offsets: &[u32]) -> Vec<u8> {
    let mut body = Vec::with_capacity(4 + offsets.len() * 4);
    body.extend_from_slice(&(offsets.len() as u32).to_be_bytes());
    for &o in offsets {
        body.extend_from_slice(&o.to_be_bytes());
    }
    make_full_box(b"stco", 0, 0, &body)
}

fn read_timescale(data: &[u8], box_node: &Mp4Box) -> i32 {
    let Some(&v) = data.get(box_node.body_start) else {
        return -1;
    };
    let off = if v == 1 {
        box_node.body_start + 20
    } else {
        box_node.body_start + 12
    };
    u32_be(data, off).map_or(-1, |val| val as i32)
}

fn read_track_id(data: &[u8], tkhd: &Mp4Box) -> i32 {
    let Some(&v) = data.get(tkhd.body_start) else {
        return -1;
    };
    let off = if v == 1 {
        tkhd.body_start + 20
    } else {
        tkhd.body_start + 12
    };
    u32_be(data, off).map_or(-1, |val| val as i32)
}

fn patch_duration(box_bytes: &[u8], duration: i64) -> Vec<u8> {
    let mut out = box_bytes.to_vec();
    if out.len() < 12 {
        return out;
    }
    let v = out[8];
    let body = 8usize;
    let off = match &out[4..8] {
        b"mdhd" => {
            if v == 1 {
                body + 24
            } else {
                body + 16
            }
        }
        b"tkhd" => {
            if v == 1 {
                body + 28
            } else {
                body + 20
            }
        }
        _ => return out,
    };
    let need = if v == 1 { 8 } else { 4 };
    if off + need > out.len() {
        return out;
    }
    let dur_u64 = duration as u64;
    if v == 1 {
        put_u32_be(&mut out, off, (dur_u64 >> 32) as u32);
        put_u32_be(&mut out, off + 4, dur_u64 as u32);
    } else {
        put_u32_be(&mut out, off, dur_u64 as u32);
    }
    out
}

fn patch_mvhd_duration(data: &[u8], mvhd: &Mp4Box, duration: i64) -> Vec<u8> {
    let mut out = data[mvhd.start..mvhd.body_end].to_vec();
    if out.len() < 12 {
        return out;
    }
    let v = out[8];
    let body = 8usize;
    let off = if v == 1 { body + 24 } else { body + 16 };
    let need = if v == 1 { 8 } else { 4 };
    if off + need > out.len() {
        return out;
    }
    let dur_u64 = duration as u64;
    if v == 1 {
        put_u32_be(&mut out, off, (dur_u64 >> 32) as u32);
        put_u32_be(&mut out, off + 4, dur_u64 as u32);
    } else {
        put_u32_be(&mut out, off, dur_u64 as u32);
    }
    out
}

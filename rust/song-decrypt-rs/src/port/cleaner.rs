//! MP4 DRM header cleaner (`pssh`, `sinf`/`enca`/`enct`, `trex`, fragment CENC boxes, `ftyp`).

use std::borrow::Cow;

use super::mp4::{self, find_box, find_top, make_box, put_u32_be, u32_be};

fn is_container(t: &[u8; 4]) -> bool {
    matches!(
        t,
        b"moov"
            | b"trak"
            | b"mdia"
            | b"minf"
            | b"stbl"
            | b"dinf"
            | b"udta"
            | b"mvex"
            | b"edts"
            | b"sinf"
            | b"schi"
            | b"meta"
            | b"ilst"
    )
}

fn is_fragment_drm_box(t: &[u8; 4]) -> bool {
    matches!(t, b"senc" | b"saiz" | b"saio" | b"sdtp" | b"sgpd" | b"sbgp")
}

pub(crate) fn strip_drm_headers(data: Vec<u8>) -> Vec<u8> {
    let mut current = match strip_pssh(&data) {
        Cow::Borrowed(_) => data,
        Cow::Owned(v) => v,
    };
    if let Cow::Owned(v) = strip_sample_entry_encryption(&current) {
        current = v;
    }
    normalize_trex_in_place(&mut current);
    if let Cow::Owned(v) = strip_fragment_encryption(&current) {
        current = v;
    }
    current
}

pub(crate) fn normalize_trex_in_place(data: &mut [u8]) {
    let Some(moov) = find_top(data, b"moov") else {
        return;
    };
    let Some(mvex) = find_box(data, b"mvex", moov.body_start, moov.body_end) else {
        return;
    };
    let mut patches: Vec<(usize, bool, bool)> = Vec::new();
    for trex in mp4::boxes(data, mvex.body_start, mvex.body_end) {
        if &trex.box_type != b"trex" || trex.size < 32 || trex.start.saturating_add(32) > data.len()
        {
            continue;
        }
        let box_start = trex.start;
        let desc_idx = be32(data, box_start + 16);
        let duration = be32(data, box_start + 20);
        if desc_idx < 1 || duration <= 0 {
            patches.push((box_start, desc_idx < 1, duration <= 0));
        }
    }
    for (box_start, fix_desc, fix_dur) in patches {
        if fix_desc {
            put_u32_be(data, box_start + 16, 1);
        }
        if fix_dur {
            put_u32_be(data, box_start + 20, 1024);
        }
    }
}

pub(crate) fn strip_pssh(data: &[u8]) -> Cow<'_, [u8]> {
    if data.len() < 16 {
        return Cow::Borrowed(data);
    }
    let top = mp4::boxes(data, 0, data.len());
    let has_pssh = top
        .iter()
        .any(|b| &b.box_type == b"moov" && count_pssh(data, b.body_start, b.body_end) > 0);
    if !has_pssh {
        return Cow::Borrowed(data);
    }
    let mut out = Vec::with_capacity(data.len());
    for b in top {
        if &b.box_type != b"moov" || count_pssh(data, b.body_start, b.body_end) == 0 {
            out.extend_from_slice(&data[b.start..b.body_end]);
            continue;
        }
        let body = rebuild_without_pssh(data, b.body_start, b.body_end);
        out.extend_from_slice(&make_box(b"moov", &body));
    }
    Cow::Owned(out)
}

pub(crate) fn strip_sample_entry_encryption(data: &[u8]) -> Cow<'_, [u8]> {
    if data.len() < 16 {
        return Cow::Borrowed(data);
    }
    let Some(moov_box) = find_top(data, b"moov") else {
        return Cow::Borrowed(data);
    };
    let moov_slice = &data[moov_box.start..moov_box.body_end];

    let mut sinf_positions = Vec::with_capacity(4);
    let mut search_from = 0usize;
    while let Some(pos) = find_bytes(moov_slice, b"sinf", search_from) {
        sinf_positions.push(pos);
        search_from = pos + 1;
    }
    if sinf_positions.is_empty() {
        return Cow::Borrowed(data);
    }

    let ancestors = collect_size_field_offsets(moov_slice);
    let mut new_moov = Vec::with_capacity(moov_slice.len());
    let mut copied_up_to = 0usize;
    let mut handled = 0usize;
    let mut removed_total = 0i32;

    for pos in sinf_positions {
        if pos < 4 {
            continue;
        }
        let sinf_size_i32 = be32(moov_slice, pos - 4);
        if sinf_size_i32 < 16 {
            continue;
        }
        let sinf_size = sinf_size_i32 as usize;
        let sinf_start = pos - 4;
        let Some(sinf_end) = sinf_start.checked_add(sinf_size) else {
            continue;
        };
        if sinf_end > moov_slice.len() || pos + 12 > moov_slice.len() {
            continue;
        }
        let first_child = &moov_slice[pos + 8..pos + 12];
        if first_child != b"frma" && first_child != b"schm" {
            continue;
        }

        let Some(h) = find_sample_entry_start(moov_slice, sinf_start) else {
            continue;
        };
        if h < copied_up_to {
            continue;
        }
        let e_size_i32 = be32(moov_slice, h);
        if e_size_i32 <= sinf_size_i32 {
            continue;
        }
        let e_size = e_size_i32 as usize;
        let Some(e_end) = h.checked_add(e_size) else {
            continue;
        };
        if e_end > moov_slice.len() {
            continue;
        }

        let Some(frma_pos) = find_bytes(moov_slice, b"frma", pos) else {
            continue;
        };
        if frma_pos + 8 > sinf_end {
            continue;
        }
        let orig = &moov_slice[frma_pos + 4..frma_pos + 8];

        new_moov.extend_from_slice(&moov_slice[copied_up_to..h]);
        let entry = &moov_slice[h..e_end];
        let rel = sinf_start - h;
        let sinf_end_in_entry = rel + sinf_size;
        let tail_len = entry.len().saturating_sub(sinf_end_in_entry);
        let entry_out_start = new_moov.len();
        let out_entry_len = entry.len() - sinf_size;
        new_moov.resize(entry_out_start + out_entry_len, 0);
        let out_entry = &mut new_moov[entry_out_start..entry_out_start + out_entry_len];
        if tail_len > 0 {
            let src_start = entry.len() - tail_len;
            let dst_start = out_entry.len() - tail_len;
            out_entry[dst_start..].copy_from_slice(&entry[src_start..]);
        }
        if rel > 0 {
            let n = rel.min(out_entry.len());
            out_entry[..n].copy_from_slice(&entry[..n]);
        }
        if out_entry.len() >= 8 {
            out_entry[4..8].copy_from_slice(orig);
            put_u32_be(out_entry, 0, out_entry.len() as u32);
        }
        copied_up_to = e_end;
        handled += 1;
        removed_total = removed_total.wrapping_add(sinf_size_i32);
    }

    if handled == 0 {
        return Cow::Borrowed(data);
    }
    new_moov.extend_from_slice(&moov_slice[copied_up_to..]);

    for off in ancestors {
        if off + 4 > new_moov.len() {
            continue;
        }
        let old = be32(&new_moov, off);
        if old < 8i32.wrapping_add(removed_total) {
            continue;
        }
        put_u32_be(&mut new_moov, off, old.wrapping_sub(removed_total) as u32);
    }

    let mut out = Vec::with_capacity(data.len() - moov_slice.len() + new_moov.len());
    out.extend_from_slice(&data[..moov_box.start]);
    out.extend_from_slice(&new_moov);
    out.extend_from_slice(&data[moov_box.body_end..]);
    Cow::Owned(out)
}

pub(crate) fn strip_fragment_encryption(data: &[u8]) -> Cow<'_, [u8]> {
    if data.len() < 16 {
        return Cow::Borrowed(data);
    }
    let top = mp4::boxes(data, 0, data.len());
    let mut mdat_header = vec![8usize; top.len()];
    for i in 0..top.len() {
        if &top[i].box_type != b"moof" {
            continue;
        }
        if let Some(next) = top.get(i + 1)
            && &next.box_type == b"mdat"
        {
            mdat_header[i] = (next.body_start - next.start).max(8);
        }
    }

    // Build directly into one output buffer once the first moof actually changes; avoid copying
    // all mdat payloads twice.
    let mut out: Option<Vec<u8>> = None;

    for (bi, b) in top.iter().enumerate() {
        if &b.box_type != b"moof" {
            if let Some(buf) = out.as_mut() {
                buf.extend_from_slice(&data[b.start..b.body_end]);
            }
            continue;
        }
        let moof_kids = mp4::boxes(data, b.body_start, b.body_end);
        if moof_kids.is_empty() {
            if let Some(buf) = out.as_mut() {
                buf.extend_from_slice(&data[b.start..b.body_end]);
            }
            continue;
        }
        let mut moof_changed = false;
        let mut moof_body = Vec::with_capacity(b.size);
        for k in moof_kids {
            if &k.box_type != b"traf" {
                moof_body.extend_from_slice(&data[k.start..k.body_end]);
                continue;
            }
            let traf_kids = mp4::boxes(data, k.body_start, k.body_end);
            let traf_has_drm = traf_kids.iter().any(|c| is_fragment_drm_box(&c.box_type));
            if traf_has_drm {
                moof_changed = true;
                let mut traf_body = Vec::with_capacity(k.size);
                for c in traf_kids {
                    if !is_fragment_drm_box(&c.box_type) {
                        traf_body.extend_from_slice(&data[c.start..c.body_end]);
                    }
                }
                moof_body.extend_from_slice(&make_box(b"traf", &traf_body));
            } else {
                moof_body.extend_from_slice(&data[k.start..k.body_end]);
            }
        }
        if moof_changed {
            let buf = out.get_or_insert_with(|| {
                let mut v = Vec::with_capacity(data.len());
                for prev in &top[..bi] {
                    v.extend_from_slice(&data[prev.start..prev.body_end]);
                }
                v
            });
            let mut new_moof = make_box(b"moof", &moof_body);
            let shrink_delta = (b.size as i32).wrapping_sub(new_moof.len() as i32);
            let min_want = (new_moof.len() + mdat_header[bi]) as i32;
            retarget_trun_data_offset(&mut new_moof, shrink_delta, min_want);
            buf.extend_from_slice(&new_moof);
        } else if let Some(buf) = out.as_mut() {
            buf.extend_from_slice(&data[b.start..b.body_end]);
        }
    }

    match out {
        Some(v) => Cow::Owned(v),
        None => Cow::Borrowed(data),
    }
}

fn retarget_trun_data_offset(moof: &mut [u8], shrink_delta: i32, min_want: i32) {
    let mut off = 8usize;
    while off + 8 <= moof.len() {
        let size_i32 = be32(moof, off);
        if size_i32 < 8 {
            break;
        }
        let size = size_i32 as usize;
        if off.saturating_add(size) > moof.len() {
            break;
        }
        if &moof[off + 4..off + 8] == b"traf" {
            let traf_end = off + size;
            let mut c = off + 8;
            while c + 8 <= traf_end {
                let cs_i32 = be32(moof, c);
                if cs_i32 < 8 {
                    break;
                }
                let cs = cs_i32 as usize;
                if c.saturating_add(cs) > traf_end {
                    break;
                }
                if &moof[c + 4..c + 8] == b"trun" {
                    let flags = be32(moof, c + 8) & 0x00FF_FFFF;
                    if flags & 0x0000_0001 != 0 && c + 20 <= traf_end {
                        let old_offset = be32(moof, c + 16);
                        let adjusted = old_offset.wrapping_sub(shrink_delta);
                        let target = if adjusted >= min_want {
                            adjusted
                        } else {
                            min_want
                        };
                        put_u32_be(moof, c + 16, target as u32);
                    }
                }
                c += cs;
            }
        }
        off += size;
    }
}

pub(crate) fn normalize_ftyp(data: &mut [u8]) {
    if data.len() < 16 || &data[4..8] != b"ftyp" {
        return;
    }
    let Some(size_u32) = u32_be(data, 0) else {
        return;
    };
    let size = size_u32 as usize;
    if size < 16 || size > data.len() {
        return;
    }
    if &data[8..11] == b"mp4" {
        data[8..12].copy_from_slice(b"iso5");
    }
    let mut off = 16usize;
    while off + 4 <= size {
        if &data[off..off + 3] == b"mp4" {
            match data[off + 3] {
                b'1' => data[off..off + 4].copy_from_slice(b"iso5"),
                b'2' => data[off..off + 4].copy_from_slice(b"isom"),
                _ => {}
            }
        }
        off += 4;
    }
}

fn collect_size_field_offsets(data: &[u8]) -> Vec<usize> {
    let mut out = Vec::with_capacity(12);
    if let Some(moov) = find_top_level_offset(data, b"moov") {
        collect_stsd_path(data, moov, &mut out, 0);
    }
    out
}

fn collect_stsd_path(data: &[u8], box_start: usize, out: &mut Vec<usize>, depth: usize) -> bool {
    if depth > 8 {
        return false;
    }
    let size_i32 = be32(data, box_start);
    if size_i32 < 8 {
        return false;
    }
    let size = size_i32 as usize;
    if box_start.saturating_add(size) > data.len() {
        return false;
    }
    let box_type = &data[box_start + 4..box_start + 8];
    if box_type == b"stsd" {
        if !stsd_has_sinf(data, box_start, size) {
            return false;
        }
        out.push(box_start);
        return true;
    }
    if !matches!(box_type, b"moov" | b"trak" | b"mdia" | b"minf" | b"stbl") {
        return false;
    }
    let end = box_start + size;
    let mut child = box_start + 8;
    while child + 8 <= end {
        let cs_i32 = be32(data, child);
        if cs_i32 < 8 {
            break;
        }
        let cs = cs_i32 as usize;
        if child.saturating_add(cs) > end {
            break;
        }
        if collect_stsd_path(data, child, out, depth + 1) {
            out.push(box_start);
            return true;
        }
        child += cs;
    }
    false
}

fn stsd_has_sinf(data: &[u8], stsd_start: usize, stsd_size: usize) -> bool {
    let end = stsd_start + stsd_size;
    let mut p = stsd_start + 16;
    let mut guard = 0usize;
    while p + 8 <= end && guard < 16 {
        let es_i32 = be32(data, p);
        if es_i32 < 8 {
            break;
        }
        let es = es_i32 as usize;
        if p.saturating_add(es) > end {
            break;
        }
        let et = &data[p + 4..p + 8];
        if et == b"enca" || et == b"enct" {
            let entry_end = (p + es).min(data.len());
            if find_bytes(&data[..entry_end], b"sinf", p + 8).is_some() {
                return true;
            }
        }
        p += es;
        guard += 1;
    }
    false
}

fn find_top_level_offset(data: &[u8], target: &[u8; 4]) -> Option<usize> {
    let mut off = 0usize;
    while off + 8 <= data.len() {
        let size_i32 = be32(data, off);
        if size_i32 < 8 {
            return None;
        }
        let size = size_i32 as usize;
        if off.saturating_add(size) > data.len() {
            return None;
        }
        if &data[off + 4..off + 8] == target {
            return Some(off);
        }
        off += size;
    }
    None
}

fn find_sample_entry_start(data: &[u8], sinf_start: usize) -> Option<usize> {
    let mut best: Option<usize> = None;
    let mut best_size = i32::MAX;
    for tag in [b"enca", b"enct"] {
        let mut from = 0usize;
        while let Some(type_pos) = find_bytes(data, tag, from) {
            from = type_pos + 1;
            if type_pos < 4 {
                continue;
            }
            let h = type_pos - 4;
            let size_i32 = be32(data, h);
            if size_i32 < 16 {
                continue;
            }
            let end = h.saturating_add(size_i32 as usize);
            if end < sinf_start.saturating_add(4) {
                continue;
            }
            if h > sinf_start {
                continue;
            }
            if type_pos + 4 > end {
                continue;
            }
            if size_i32 < best_size {
                best = Some(h);
                best_size = size_i32;
            }
        }
    }
    best
}

fn count_pssh(data: &[u8], start: usize, end: usize) -> usize {
    let mut n = 0usize;
    for b in mp4::boxes(data, start, end) {
        if &b.box_type == b"pssh" {
            n += 1;
        } else if is_container(&b.box_type) {
            n += count_pssh(data, b.body_start, b.body_end);
        }
    }
    n
}

fn rebuild_without_pssh(data: &[u8], start: usize, end: usize) -> Vec<u8> {
    let mut out = Vec::with_capacity(end.saturating_sub(start));
    for b in mp4::boxes(data, start, end) {
        if &b.box_type == b"pssh" {
            continue;
        }
        if is_container(&b.box_type) {
            let body = rebuild_without_pssh(data, b.body_start, b.body_end);
            out.extend_from_slice(&make_box(&b.box_type, &body));
        } else {
            out.extend_from_slice(&data[b.start..b.body_end]);
        }
    }
    out
}

#[inline]
fn be32(data: &[u8], off: usize) -> i32 {
    data.get(off..off.saturating_add(4))
        .and_then(|s| <[u8; 4]>::try_from(s).ok())
        .map_or(-1, i32::from_be_bytes)
}

fn find_bytes(haystack: &[u8], needle: &[u8; 4], from: usize) -> Option<usize> {
    if from.saturating_add(4) > haystack.len() {
        return None;
    }
    haystack[from..]
        .windows(4)
        .position(|w| w == needle)
        .map(|rel| from + rel)
}

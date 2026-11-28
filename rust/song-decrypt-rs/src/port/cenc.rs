//! CENC (ISO/IEC 23001-7) per-sample / subsample AES-128-CTR decryption.

use aes::Aes128;
use aes::cipher::{InnerIvInit, KeyInit, KeyIvInit, StreamCipher};
use ctr::{Ctr128BE, CtrCore};

use super::mp4::{self, find_box, find_top, i32_be, u16_be, u32_be};

type Aes128Ctr = Ctr128BE<Aes128>;

#[derive(Clone, Copy, Debug)]
struct SubSample {
    clear: i32,
    encrypted: i32,
}

#[derive(Debug)]
pub(crate) struct FragmentInfo {
    pub(crate) sizes: Vec<i32>,
    ivs: Vec<[u8; 16]>,
    subsamples: Vec<Vec<SubSample>>,
    data_offset: i32,
}

#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct DecryptStats {
    pub(crate) fragments: usize,
    pub(crate) samples: usize,
    pub(crate) bytes: u64,
}

#[derive(Clone, Copy)]
struct DecryptJob {
    offset: usize,
    len: usize,
    iv: [u8; 16],
}

pub(crate) fn expand_iv(iv: &[u8]) -> [u8; 16] {
    let mut out = [0u8; 16];
    let n = iv.len().min(8);
    out[..n].copy_from_slice(&iv[..n]);
    out
}

pub(crate) fn aes_ctr_decrypt(key: &[u8; 16], iv: &[u8; 16], data: &[u8]) -> Vec<u8> {
    let mut out = data.to_vec();
    let mut cipher = Aes128Ctr::new(key.into(), iv.into());
    cipher.apply_keystream(&mut out);
    out
}

pub(crate) fn parse_fragment(buf: &[u8], moof_start: usize) -> Option<FragmentInfo> {
    let moof = find_box(buf, b"moof", moof_start, buf.len())?;
    if moof.start != moof_start {
        return None;
    }
    let traf = find_box(buf, b"traf", moof.body_start, moof.body_end)?;

    let mut default_sample_size = find_trex_default_sample_size(buf);
    if let Some(tfhd) = find_box(buf, b"tfhd", traf.body_start, traf.body_end)
        && tfhd.body_start.saturating_add(8) <= tfhd.body_end
    {
        let tf_flags = u32_be(buf, tfhd.body_start)? & 0x00FF_FFFF;
        let mut fp = tfhd.body_start + 8;
        if tf_flags & 0x0000_0001 != 0 {
            fp = fp.saturating_add(8);
        }
        if tf_flags & 0x0000_0002 != 0 {
            fp = fp.saturating_add(4);
        }
        if tf_flags & 0x0000_0008 != 0 {
            fp = fp.saturating_add(4);
        }
        if tf_flags & 0x0000_0010 != 0 && fp.saturating_add(4) <= tfhd.body_end {
            default_sample_size = u32_be(buf, fp)? as i32;
        }
    }

    let trun = find_box(buf, b"trun", traf.body_start, traf.body_end)?;
    let t_off = trun.body_start;
    if t_off.saturating_add(8) > trun.body_end {
        return None;
    }
    let t_flags = u32_be(buf, t_off)? & 0x00FF_FFFF;
    let mut p = t_off + 4;
    let sample_count_u32 = u32_be(buf, p)?;
    if sample_count_u32 > 2_000_000 {
        return None;
    }
    let sample_count = sample_count_u32 as usize;
    p += 4;

    let mut data_offset_rel: i32 = -1;
    if t_flags & 0x0000_0001 != 0 {
        if p.saturating_add(4) > trun.body_end {
            return None;
        }
        data_offset_rel = i32_be(buf, p)?;
        p += 4;
    }
    if t_flags & 0x0000_0004 != 0 {
        if p.saturating_add(4) > trun.body_end {
            return None;
        }
        p += 4;
    }

    let per_entry: usize = usize::from(t_flags & 0x0000_0100 != 0) * 4
        + usize::from(t_flags & 0x0000_0200 != 0) * 4
        + usize::from(t_flags & 0x0000_0400 != 0) * 4
        + usize::from(t_flags & 0x0000_0800 != 0) * 4;
    if per_entry > 0 && (sample_count as u64) * (per_entry as u64) > (trun.body_end - p) as u64 {
        return None;
    }

    let mut sizes = Vec::with_capacity(sample_count.min(16_384));
    for _ in 0..sample_count {
        let mut size = default_sample_size;
        if t_flags & 0x0000_0100 != 0 {
            p = p.saturating_add(4);
        }
        if t_flags & 0x0000_0200 != 0 {
            if p.saturating_add(4) > trun.body_end {
                break;
            }
            size = u32_be(buf, p)? as i32;
            p += 4;
        }
        if t_flags & 0x0000_0400 != 0 {
            p = p.saturating_add(4);
        }
        if t_flags & 0x0000_0800 != 0 {
            p = p.saturating_add(4);
        }
        sizes.push(size);
    }

    let senc = find_box(buf, b"senc", traf.body_start, traf.body_end)?;
    let s_off = senc.body_start;
    if s_off.saturating_add(8) > senc.body_end {
        return None;
    }
    let s_flags = u32_be(buf, s_off)? & 0x00FF_FFFF;
    let mut sp = s_off + 4;
    let senc_count_u32 = u32_be(buf, sp)?;
    if senc_count_u32 > 2_000_000 {
        return None;
    }
    let senc_count = senc_count_u32 as usize;
    sp += 4;

    let has_subsample = (s_flags & 0x0000_0002) != 0;
    let iv_size: usize = if has_subsample {
        tenc_iv_size(buf)
    } else {
        let per = senc
            .body_end
            .saturating_sub(sp)
            .checked_div(senc_count)
            .unwrap_or(0);
        if per == 8 || per == 16 {
            per
        } else {
            tenc_iv_size(buf)
        }
    };

    let mut ivs = Vec::with_capacity(senc_count.min(16_384));
    let mut subsamples = Vec::with_capacity(senc_count.min(16_384));
    for _ in 0..senc_count {
        if sp.saturating_add(iv_size) > senc.body_end {
            break;
        }
        let mut iv = [0u8; 16];
        let copy_len = iv_size.min(16);
        iv[..copy_len].copy_from_slice(&buf[sp..sp + copy_len]);
        sp += iv_size;

        let mut subs = Vec::new();
        if has_subsample && sp.saturating_add(2) <= senc.body_end {
            let count = usize::from(u16_be(buf, sp)?);
            sp += 2;
            subs.reserve(count);
            for _ in 0..count {
                if sp.saturating_add(6) > senc.body_end {
                    break;
                }
                let clear = i32::from(u16_be(buf, sp)?);
                let enc_u32 = u32_be(buf, sp + 2)?;
                let encrypted = i32::try_from(enc_u32).unwrap_or(0);
                sp += 6;
                subs.push(SubSample { clear, encrypted });
            }
        }
        ivs.push(iv);
        subsamples.push(subs);
    }

    let data_offset = if data_offset_rel >= 0 {
        (moof.start as i32).wrapping_add(data_offset_rel)
    } else if let Some(mdat) = find_box(buf, b"mdat", moof.body_end, buf.len()) {
        mdat.body_start as i32
    } else {
        moof.body_end as i32
    };

    Some(FragmentInfo {
        sizes,
        ivs,
        subsamples,
        data_offset,
    })
}

fn collect_fragment_jobs(buf_len: usize, info: &FragmentInfo, jobs: &mut Vec<DecryptJob>) -> u64 {
    let mut cursor = info.data_offset;
    let n = info.sizes.len().min(info.ivs.len());
    let mut total = 0u64;

    for i in 0..n {
        let size = info.sizes[i];
        if size <= 0 {
            continue;
        }
        if cursor < 0 {
            break;
        }
        let cur_u = cursor as usize;
        let size_u = size as usize;
        if cur_u > buf_len || size_u > buf_len - cur_u {
            break;
        }
        let iv = expand_iv(&info.ivs[i]);
        let subs = info.subsamples.get(i).map(Vec::as_slice).unwrap_or(&[]);
        if subs.is_empty() {
            jobs.push(DecryptJob {
                offset: cur_u,
                len: size_u,
                iv,
            });
            total += size_u as u64;
        } else {
            let mut inner = cur_u;
            let mut consumed = 0usize;
            let sample_end = cur_u + size_u;
            for ss in subs {
                let clear = ss.clear.max(0) as usize;
                let enc = ss.encrypted.max(0) as usize;
                if clear > sample_end - inner {
                    break;
                }
                let enc_start = inner + clear;
                let clamped_enc = enc.min(sample_end - enc_start);
                if clamped_enc > 0 {
                    jobs.push(DecryptJob {
                        offset: enc_start,
                        len: clamped_enc,
                        iv,
                    });
                    total += clamped_enc as u64;
                }
                inner = enc_start + clamped_enc;
                consumed = inner - cur_u;
            }
            if consumed < size_u && inner < sample_end {
                let rem = sample_end - inner;
                jobs.push(DecryptJob {
                    offset: inner,
                    len: rem,
                    iv,
                });
                total += rem as u64;
            }
        }
        cursor = cursor.wrapping_add(size);
    }

    total
}

fn execute_jobs(aes_key: &Aes128, buf: &mut [u8], jobs: &[DecryptJob], workers: usize) {
    if jobs.is_empty() {
        return;
    }
    let active_workers = workers.clamp(1, 8).min(jobs.len());
    let non_overlapping_sorted = jobs
        .windows(2)
        .all(|w| w[0].offset.saturating_add(w[0].len) <= w[1].offset);

    if active_workers <= 1 || jobs.len() < 512 || !non_overlapping_sorted {
        apply_jobs_in_place(aes_key, buf, 0, jobs);
        return;
    }

    // Spawn worker threads at most ONCE for the entire song, partitioning `buf` into disjoint
    // mutable slices with zero `unsafe` and zero per-sample allocations.
    let chunk = jobs.len().div_ceil(active_workers);
    std::thread::scope(|scope| {
        let mut remaining_buf: &mut [u8] = buf;
        let mut base_offset = 0usize;
        let mut start_idx = 0usize;
        while start_idx < jobs.len() {
            let end_idx = (start_idx + chunk).min(jobs.len());
            let slice_jobs = &jobs[start_idx..end_idx];
            if end_idx < jobs.len() {
                let split_abs = jobs[end_idx].offset;
                let split_rel = split_abs
                    .saturating_sub(base_offset)
                    .min(remaining_buf.len());
                let (head, tail) = remaining_buf.split_at_mut(split_rel);
                let chunk_base = base_offset;
                scope.spawn(move || {
                    apply_jobs_in_place(aes_key, head, chunk_base, slice_jobs);
                });
                remaining_buf = tail;
                base_offset += split_rel;
            } else {
                let chunk_base = base_offset;
                let tail_buf = remaining_buf;
                scope.spawn(move || {
                    apply_jobs_in_place(aes_key, tail_buf, chunk_base, slice_jobs);
                });
                break;
            }
            start_idx = end_idx;
        }
    });
}

fn apply_jobs_in_place(aes_key: &Aes128, buf: &mut [u8], base_offset: usize, jobs: &[DecryptJob]) {
    for job in jobs {
        let Some(rel) = job.offset.checked_sub(base_offset) else {
            continue;
        };
        let Some(end) = rel.checked_add(job.len) else {
            continue;
        };
        if let Some(target) = buf.get_mut(rel..end) {
            let core = CtrCore::<Aes128, ctr::flavors::Ctr128BE>::inner_iv_init(
                aes_key.clone(),
                (&job.iv).into(),
            );
            let mut cipher = Aes128Ctr::from_core(core);
            cipher.apply_keystream(target);
        }
    }
}

pub(crate) fn decrypt_whole_file(key: &[u8; 16], buf: &mut [u8], workers: usize) -> DecryptStats {
    let mut stats = DecryptStats::default();
    let aes_key = Aes128::new(key.into());
    let top = mp4::boxes(buf, 0, buf.len());
    let mut all_jobs = Vec::with_capacity(1024);

    for b in top {
        if &b.box_type != b"moof" {
            continue;
        }
        let Some(info) = parse_fragment(buf, b.start) else {
            continue;
        };
        let bytes = collect_fragment_jobs(buf.len(), &info, &mut all_jobs);
        stats.fragments += 1;
        stats.samples += info.sizes.len();
        stats.bytes += bytes;
    }

    execute_jobs(&aes_key, buf, &all_jobs, workers);
    stats
}

fn find_trex_default_sample_size(buf: &[u8]) -> i32 {
    let Some(moov) = find_top(buf, b"moov") else {
        return 0;
    };
    let Some(mvex) = find_box(buf, b"mvex", moov.body_start, moov.body_end) else {
        return 0;
    };
    let Some(trex) = find_box(buf, b"trex", mvex.body_start, mvex.body_end) else {
        return 0;
    };
    if trex.body_start.saturating_add(20) > trex.body_end {
        return 0;
    }
    u32_be(buf, trex.body_start + 16).unwrap_or(0) as i32
}

fn tenc_iv_size(buf: &[u8]) -> usize {
    let Some(moov) = find_top(buf, b"moov") else {
        return 8;
    };
    let end = moov.body_end.min(buf.len());
    let mut i = moov.body_start;
    while i.saturating_add(12) <= end {
        if &buf[i..i + 4] == b"tenc" {
            let body = i + 4;
            if body + 8 <= end {
                let sz = usize::from(buf[body + 7]);
                if sz == 8 || sz == 16 {
                    return sz;
                }
            }
        }
        i += 1;
    }
    8
}

//! ISO BMFF (MP4) box traversal and big-endian readers.

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Mp4Box {
    pub(crate) box_type: [u8; 4],
    pub(crate) start: usize,
    pub(crate) size: usize,
    pub(crate) body_start: usize,
    pub(crate) body_end: usize,
}

#[inline]
pub(crate) fn u16_be(data: &[u8], off: usize) -> Option<u16> {
    let bytes: [u8; 2] = data.get(off..off.checked_add(2)?)?.try_into().ok()?;
    Some(u16::from_be_bytes(bytes))
}

#[inline]
pub(crate) fn u32_be(data: &[u8], off: usize) -> Option<u32> {
    let bytes: [u8; 4] = data.get(off..off.checked_add(4)?)?.try_into().ok()?;
    Some(u32::from_be_bytes(bytes))
}

#[inline]
pub(crate) fn i32_be(data: &[u8], off: usize) -> Option<i32> {
    let bytes: [u8; 4] = data.get(off..off.checked_add(4)?)?.try_into().ok()?;
    Some(i32::from_be_bytes(bytes))
}

#[inline]
pub(crate) fn u64_be(data: &[u8], off: usize) -> Option<u64> {
    let bytes: [u8; 8] = data.get(off..off.checked_add(8)?)?.try_into().ok()?;
    Some(u64::from_be_bytes(bytes))
}

#[inline]
pub(crate) fn put_u32_be(buf: &mut [u8], off: usize, val: u32) {
    if let Some(dst) = buf.get_mut(off..off.saturating_add(4)) {
        dst.copy_from_slice(&val.to_be_bytes());
    }
}

pub(crate) fn boxes(data: &[u8], start: usize, end: usize) -> Vec<Mp4Box> {
    let end = end.min(data.len());
    let mut out = Vec::with_capacity(8);
    let mut off = start;
    while off.saturating_add(8) <= end {
        let Some(raw_size) = u32_be(data, off) else {
            break;
        };
        let Some(type_slice) = data.get(off + 4..off + 8) else {
            break;
        };
        let mut box_type = [0u8; 4];
        box_type.copy_from_slice(type_slice);

        let mut header_len: usize = 8;
        let box_size: u64 = if raw_size == 1 {
            if off.saturating_add(16) > end {
                break;
            }
            header_len = 16;
            match u64_be(data, off + 8) {
                Some(v) => v,
                None => break,
            }
        } else if raw_size == 0 {
            (end - off) as u64
        } else {
            u64::from(raw_size)
        };

        if box_size < header_len as u64 {
            break;
        }
        if box_size > (end - off) as u64 {
            break;
        }
        let Ok(size) = usize::try_from(box_size) else {
            break;
        };
        let body_start = off + header_len;
        let body_end = off + size;
        out.push(Mp4Box {
            box_type,
            start: off,
            size,
            body_start,
            body_end,
        });
        off = body_end;
    }
    out
}

pub(crate) fn find_box(data: &[u8], target: &[u8; 4], start: usize, end: usize) -> Option<Mp4Box> {
    boxes(data, start, end)
        .into_iter()
        .find(|b| &b.box_type == target)
}

pub(crate) fn find_top(data: &[u8], target: &[u8; 4]) -> Option<Mp4Box> {
    find_box(data, target, 0, data.len())
}

pub(crate) fn make_box(box_type: &[u8; 4], payload: &[u8]) -> Vec<u8> {
    let total = 8 + payload.len();
    let mut out = Vec::with_capacity(total);
    out.extend_from_slice(&(total as u32).to_be_bytes());
    out.extend_from_slice(box_type);
    out.extend_from_slice(payload);
    out
}

pub(crate) fn make_full_box(
    box_type: &[u8; 4],
    version: u8,
    flags: u32,
    payload: &[u8],
) -> Vec<u8> {
    let total = 12 + payload.len();
    let mut out = Vec::with_capacity(total);
    out.extend_from_slice(&(total as u32).to_be_bytes());
    out.extend_from_slice(box_type);
    let vf = (u32::from(version) << 24) | (flags & 0x00FF_FFFF);
    out.extend_from_slice(&vf.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

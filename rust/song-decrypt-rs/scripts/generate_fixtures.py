#!/usr/bin/env python3
"""Generate deterministic CENC-encrypted fMP4/MP4 fixtures and rust-anything record inputs."""

import json
import os
import struct
from pathlib import Path

# Pure-Python AES-128 (FIPS 197) for deterministic, zero-dependency fixture encryption.
SBOX = [
    0x63, 0x7C, 0x77, 0x7B, 0xF2, 0x6B, 0x6F, 0xC5, 0x30, 0x01, 0x67, 0x2B, 0xFE, 0xD7, 0xAB, 0x76,
    0xCA, 0x82, 0xC9, 0x7D, 0xFA, 0x59, 0x47, 0xF0, 0xAD, 0xD4, 0xA2, 0xAF, 0x9C, 0xA4, 0x72, 0xC0,
    0xB7, 0xFD, 0x93, 0x26, 0x36, 0x3F, 0xF7, 0xCC, 0x34, 0xA5, 0xE5, 0xF1, 0x71, 0xD8, 0x31, 0x15,
    0x04, 0xC7, 0x23, 0xC3, 0x18, 0x96, 0x05, 0x9A, 0x07, 0x12, 0x80, 0xE2, 0xEB, 0x27, 0xB2, 0x75,
    0x09, 0x83, 0x2C, 0x1A, 0x1B, 0x6E, 0x5A, 0xA0, 0x52, 0x3B, 0xD6, 0xB3, 0x29, 0xE3, 0x2F, 0x84,
    0x53, 0xD1, 0x00, 0xED, 0x20, 0xFC, 0xB1, 0x5B, 0x6A, 0xCB, 0xBE, 0x39, 0x4A, 0x4C, 0x58, 0xCF,
    0xD0, 0xEF, 0xAA, 0xFB, 0x43, 0x4D, 0x33, 0x85, 0x45, 0xF9, 0x02, 0x7F, 0x50, 0x3C, 0x9F, 0xA8,
    0x51, 0xA3, 0x40, 0x8F, 0x92, 0x9D, 0x38, 0xF5, 0xBC, 0xB6, 0xDA, 0x21, 0x10, 0xFF, 0xF3, 0xD2,
    0xCD, 0x0C, 0x13, 0xEC, 0x5F, 0x97, 0x44, 0x17, 0xC4, 0xA7, 0x7E, 0x3D, 0x64, 0x5D, 0x19, 0x73,
    0x60, 0x81, 0x4F, 0xDC, 0x22, 0x2A, 0x90, 0x88, 0x46, 0xEE, 0xB8, 0x14, 0xDE, 0x5E, 0x0B, 0xDB,
    0xE0, 0x32, 0x3A, 0x0A, 0x49, 0x06, 0x24, 0x5C, 0xC2, 0xD3, 0xAC, 0x62, 0x91, 0x95, 0xE4, 0x79,
    0xE7, 0xC8, 0x37, 0x6D, 0x8D, 0xD5, 0x4E, 0xA9, 0x6C, 0x56, 0xF4, 0xEA, 0x65, 0x7A, 0xAE, 0x08,
    0xBA, 0x78, 0x25, 0x2E, 0x1C, 0xA6, 0xB4, 0xC6, 0xE8, 0xDD, 0x74, 0x1F, 0x4B, 0xBD, 0x8B, 0x8A,
    0x70, 0x3E, 0xB5, 0x66, 0x48, 0x03, 0xF6, 0x0E, 0x61, 0x35, 0x57, 0xB9, 0x86, 0xC1, 0x1D, 0x9E,
    0xE1, 0xF8, 0x98, 0x11, 0x69, 0xD9, 0x8E, 0x94, 0x9B, 0x1E, 0x87, 0xE9, 0xCE, 0x55, 0x28, 0xDF,
    0x8C, 0xA1, 0x89, 0x0D, 0xBF, 0xE6, 0x42, 0x68, 0x41, 0x99, 0x2D, 0x0F, 0xB0, 0x54, 0xBB, 0x16,
]
RCON = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36]


def xtime(v: int) -> int:
    r = (v << 1) & 0xFF
    return r ^ 0x1B if (v & 0x80) else r


def aes128_expand(key: bytes) -> list[int]:
    exp = list(key)
    rcon_i = 0
    while len(exp) < 176:
        t = exp[-4:]
        if len(exp) % 16 == 0:
            t = [SBOX[t[1]] ^ RCON[rcon_i], SBOX[t[2]], SBOX[t[3]], SBOX[t[0]]]
            rcon_i += 1
        for i in range(4):
            exp.append(exp[-16] ^ t[i])
    return exp


def aes128_block(exp: list[int], block: bytes) -> bytes:
    s = list(block)
    for i in range(16):
        s[i] ^= exp[i]
    for rnd in range(1, 10):
        s = [SBOX[b] for b in s]
        s = [s[((c + r) % 4) * 4 + r] for c in range(4) for r in range(4)]
        for c in range(4):
            a0, a1, a2, a3 = s[c * 4 : c * 4 + 4]
            s[c * 4] = xtime(a0) ^ xtime(a1) ^ a1 ^ a2 ^ a3
            s[c * 4 + 1] = a0 ^ xtime(a1) ^ xtime(a2) ^ a2 ^ a3
            s[c * 4 + 2] = a0 ^ a1 ^ xtime(a2) ^ xtime(a3) ^ a3
            s[c * 4 + 3] = xtime(a0) ^ a0 ^ a1 ^ a2 ^ xtime(a3)
        base = rnd * 16
        for i in range(16):
            s[i] ^= exp[base + i]
    s = [SBOX[b] for b in s]
    s = [s[((c + r) % 4) * 4 + r] for c in range(4) for r in range(4)]
    for i in range(16):
        s[i] ^= exp[160 + i]
    return bytes(s)


def aes128_ctr(key: bytes, iv16: bytes, data: bytes) -> bytes:
    exp = aes128_expand(key)
    ctr = bytearray(iv16)
    out = bytearray(len(data))
    pos = 0
    while pos < len(data):
        ks = aes128_block(exp, bytes(ctr))
        n = min(16, len(data) - pos)
        for i in range(n):
            out[pos + i] = data[pos + i] ^ ks[i]
        pos += n
        for i in range(15, -1, -1):
            ctr[i] = (ctr[i] + 1) & 0xFF
            if ctr[i] != 0:
                break
    return bytes(out)


def box(fourcc: bytes, payload: bytes) -> bytes:
    return struct.pack(">I", 8 + len(payload)) + fourcc + payload


def fullbox(fourcc: bytes, version: int, flags: int, payload: bytes) -> bytes:
    vf = ((version & 0xFF) << 24) | (flags & 0xFFFFFF)
    return box(fourcc, struct.pack(">I", vf) + payload)


def largesize_box(fourcc: bytes, payload: bytes) -> bytes:
    return struct.pack(">I", 1) + fourcc + struct.pack(">Q", 16 + len(payload)) + payload


def make_ftyp(major: bytes, compat: list[bytes]) -> bytes:
    return box(b"ftyp", major + struct.pack(">I", 0) + b"".join(compat))


def make_mvhd(version: int, timescale: int, duration: int) -> bytes:
    if version == 1:
        body = struct.pack(">QQIQ", 0, 0, timescale, duration) + b"\x00\x01\x00\x00" + b"\x01\x00" + b"\x00" * 70 + struct.pack(">I", 2)
    else:
        body = struct.pack(">IIII", 0, 0, timescale, duration) + b"\x00\x01\x00\x00" + b"\x01\x00" + b"\x00" * 70 + struct.pack(">I", 2)
    return fullbox(b"mvhd", version, 0, body)


def make_tkhd(version: int, track_id: int, duration: int) -> bytes:
    if version == 1:
        body = struct.pack(">QQIIQ", 0, 0, track_id, 0, duration) + b"\x00" * 60
    else:
        body = struct.pack(">IIIII", 0, 0, track_id, 0, duration) + b"\x00" * 60
    return fullbox(b"tkhd", version, 3, body)


def make_mdhd(version: int, timescale: int, duration: int) -> bytes:
    if version == 1:
        body = struct.pack(">QQIQHH", 0, 0, timescale, duration, 0x55C4, 0)
    else:
        body = struct.pack(">IIIIHH", 0, 0, timescale, duration, 0x55C4, 0)
    return fullbox(b"mdhd", version, 0, body)


def make_sinf(orig_fmt: bytes, iv_size: int, schm_first: bool = False) -> bytes:
    frma = box(b"frma", orig_fmt)
    schm = fullbox(b"schm", 0, 0, b"cenc" + struct.pack(">I", 0x00010000))
    tenc = fullbox(b"tenc", 0, 0, bytes([0, 0, 1, iv_size]) + bytes(range(16)))
    schi = box(b"schi", tenc)
    if schm_first:
        return box(b"sinf", schm + frma + schi)
    return box(b"sinf", frma + schm + schi)


def make_audio_sample_entry(entry_fourcc: bytes, include_sinf: bool, iv_size: int = 8, schm_first: bool = False) -> bytes:
    # Standard 28-byte AudioSampleEntry header + esds + optional sinf
    fixed = b"\x00" * 6 + struct.pack(">H", 1) + b"\x00" * 8 + struct.pack(">HHII", 2, 16, 0, 44100 << 16)
    esds = fullbox(b"esds", 0, 0, b"\x03\x19\x00\x01\x00\x04\x11\x40\x15\x00\x00\x00\x00\x03\xe8\x00\x00\x03\xe8\x00\x05\x02\x12\x10\x06\x01\x02")
    body = fixed + esds + (make_sinf(b"mp4a", iv_size, schm_first) if include_sinf else b"")
    return box(entry_fourcc, body)


def make_pssh() -> bytes:
    widevine_sys_id = bytes.fromhex("edef8ba979d64acea3c827dcd51d21ed")
    payload = b"\x08\x01\x12\x10" + bytes(range(0x10, 0x20))
    return fullbox(b"pssh", 0, 0, widevine_sys_id + struct.pack(">I", len(payload)) + payload)


def make_trex(track_id: int, desc_idx: int, def_dur: int, def_size: int) -> bytes:
    return fullbox(b"trex", 0, 0, struct.pack(">IIIII", track_id, desc_idx, def_dur & 0xFFFFFFFF, def_size, 0))


def make_moov(
    version: int = 0,
    entry_fourcc: bytes = b"enca",
    include_sinf: bool = True,
    iv_size: int = 8,
    schm_first: bool = False,
    include_pssh: bool = True,
    include_stss: bool = False,
    include_mvex: bool = True,
    trex_desc_idx: int = 0,
    trex_def_dur: int = 0xFFFFB000,
    trex_def_size: int = 0,
) -> bytes:
    stsd = fullbox(b"stsd", 0, 0, struct.pack(">I", 1) + make_audio_sample_entry(entry_fourcc, include_sinf, iv_size, schm_first))
    stts = fullbox(b"stts", 0, 0, struct.pack(">I", 0))
    stsc = fullbox(b"stsc", 0, 0, struct.pack(">I", 0))
    stsz = fullbox(b"stsz", 0, 0, struct.pack(">II", 0, 0))
    stco = fullbox(b"stco", 0, 0, struct.pack(">I", 0))
    stss = fullbox(b"stss", 0, 0, struct.pack(">II", 1, 1)) if include_stss else b""
    stbl = box(b"stbl", stsd + stts + stsc + stsz + stco + stss)
    smhd = fullbox(b"smhd", 0, 0, struct.pack(">HH", 0, 0))
    dinf = box(b"dinf", fullbox(b"dref", 0, 0, struct.pack(">I", 1) + fullbox(b"url ", 0, 1, b"")))
    minf = box(b"minf", smhd + dinf + stbl)
    hdlr = fullbox(b"hdlr", 0, 0, b"\x00" * 4 + b"soun" + b"\x00" * 12 + b"SoundHandler\x00")
    mdia = box(b"mdia", make_mdhd(version, 44100, 0) + hdlr + minf)
    trak = box(b"trak", make_tkhd(version, 1, 0) + mdia)
    parts = [make_mvhd(version, 44100, 0), trak]
    if include_mvex:
        parts.append(box(b"mvex", make_trex(1, trex_desc_idx, trex_def_dur, trex_def_size)))
    if include_pssh:
        parts.append(make_pssh())
    return box(b"moov", b"".join(parts))


def synth_plain_sample(frag_idx: int, sample_idx: int, size: int) -> bytes:
    # Deterministic non-trivial AAC-like bytes (first byte 0x21 = element id 1)
    out = bytearray(size)
    out[0] = 0x21
    for i in range(1, size):
        out[i] = ((frag_idx * 73 + sample_idx * 31 + i * 17) ^ 0xA5) & 0xFF
    return bytes(out)


def make_fragment(
    key: bytes,
    seq: int,
    sample_sizes: list[int],
    sample_durations: list[int] | None = None,
    iv_size: int = 8,
    use_subsamples: bool = False,
    omit_trun_sizes: bool = False,
    omit_data_offset: bool = False,
    extra_drm_boxes: bool = False,
    multi_trun: bool = False,
    use_largesize_mdat: bool = False,
    base_data_offset: int | None = None,
) -> bytes:
    mfhd = fullbox(b"mfhd", 0, 0, struct.pack(">I", seq))
    tf_flags = 0
    tf_extra = bytearray()
    if base_data_offset is not None:
        tf_flags |= 0x000001
        tf_extra += struct.pack(">Q", base_data_offset)
        tf_flags |= 0x000002
        tf_extra += struct.pack(">I", 1)
    if omit_trun_sizes:
        tf_flags |= 0x000010
        tf_extra += struct.pack(">I", sample_sizes[0])
    if multi_trun:
        tf_flags |= 0x000020
        tf_extra += struct.pack(">I", 0x02000000)
    tfhd = fullbox(b"tfhd", 0, tf_flags, struct.pack(">I", 1) + bytes(tf_extra))

    mdat_payload = bytearray()
    senc_entries = bytearray()
    for idx, sz in enumerate(sample_sizes):
        plain = synth_plain_sample(seq, idx, sz)
        iv8 = struct.pack(">II", seq * 1000 + idx + 1, 0x10203040 ^ (idx * 9))
        if iv_size == 16:
            # Put non-zero bytes in bytes 8..15 to test expandIv's exact 8-byte truncation!
            iv_stored = iv8 + bytes([0xAA, 0xBB, 0xCC, 0xDD, 0x11, 0x22, 0x33, 0x44])
        else:
            iv_stored = iv8
        iv16_ctr = iv8 + b"\x00" * 8

        if not use_subsamples:
            mdat_payload += aes128_ctr(key, iv16_ctr, plain)
            senc_entries += iv_stored
        else:
            # Split sample into: clear(8), enc(32), clear(4), enc(40), plus trailing remainder!
            c1, e1, c2, e2 = 8, min(32, max(0, sz - 8)), 4, min(40, max(0, sz - 44))
            subs = [(c1, e1)]
            pos = c1 + e1
            if pos + c2 + e2 <= sz:
                subs.append((c2, e2))
                pos += c2 + e2
            out_sample = bytearray(plain)
            cur = 0
            for cl, en in subs:
                cur += cl
                if en > 0:
                    out_sample[cur : cur + en] = aes128_ctr(key, iv16_ctr, bytes(out_sample[cur : cur + en]))
                    cur += en
            if cur < sz:
                out_sample[cur:sz] = aes128_ctr(key, iv16_ctr, bytes(out_sample[cur:sz]))
            mdat_payload += out_sample
            senc_entries += iv_stored + struct.pack(">H", len(subs))
            for cl, en in subs:
                senc_entries += struct.pack(">HI", cl, en)

    senc_flags = 0x000002 if use_subsamples else 0
    senc = fullbox(b"senc", 0, senc_flags, struct.pack(">I", len(sample_sizes)) + bytes(senc_entries))
    saiz = fullbox(b"saiz", 0, 0, struct.pack(">BI", iv_size, len(sample_sizes)))
    saio = fullbox(b"saio", 0, 0, struct.pack(">II", 1, 0))
    drm_boxes = [senc, saiz, saio]
    if extra_drm_boxes:
        drm_boxes.append(fullbox(b"sdtp", 0, 0, b"\x00" * len(sample_sizes)))
        drm_boxes.append(fullbox(b"sgpd", 1, 0, b"seig" + struct.pack(">II", 0, 0)))
        drm_boxes.append(fullbox(b"sbgp", 0, 0, b"seig" + struct.pack(">I", 0)))

    def build_trun(sub_sizes: list[int], sub_durs: list[int] | None, data_off_val: int | None) -> bytes:
        flags = 0
        if data_off_val is not None:
            flags |= 0x000001
        if multi_trun:
            flags |= 0x000004  # first_sample_flags
            flags |= 0x000400  # sample_flags
            flags |= 0x000800  # composition_time_offset
        if sub_durs is not None:
            flags |= 0x000100
        if not omit_trun_sizes:
            flags |= 0x000200
        body = bytearray(struct.pack(">I", len(sub_sizes)))
        if data_off_val is not None:
            body += struct.pack(">i", data_off_val)
        if multi_trun:
            body += struct.pack(">I", 0x02000000)
        for i, sz in enumerate(sub_sizes):
            if sub_durs is not None:
                body += struct.pack(">I", sub_durs[i])
            if not omit_trun_sizes:
                body += struct.pack(">I", sz)
            if multi_trun:
                body += struct.pack(">II", 0x02000000, i * 10)
        return fullbox(b"trun", 0, flags, bytes(body))

    mdat_hdr_len = 16 if use_largesize_mdat else 8

    def assemble_moof(trun_offsets: list[int | None]) -> bytes:
        if multi_trun:
            mid = len(sample_sizes) // 2
            durs1 = sample_durations[:mid] if sample_durations else None
            durs2 = sample_durations[mid:] if sample_durations else None
            truns = [
                build_trun(sample_sizes[:mid], durs1, trun_offsets[0]),
                build_trun(sample_sizes[mid:], durs2, trun_offsets[1]),
            ]
        else:
            truns = [build_trun(sample_sizes, sample_durations, trun_offsets[0])]
        traf = box(b"traf", tfhd + b"".join(truns) + b"".join(drm_boxes))
        return box(b"moof", mfhd + traf)

    if omit_data_offset:
        moof = assemble_moof([None])
    else:
        probe = assemble_moof([0, 0] if multi_trun else [0])
        if multi_trun:
            mid = len(sample_sizes) // 2
            first_bytes = sum(sample_sizes[:mid])
            base_rel = len(probe) + mdat_hdr_len
            if base_data_offset is not None:
                # base_data_offset == moof_start in file, so relative offsets stay identical
                pass
            moof = assemble_moof([base_rel, base_rel + first_bytes])
        else:
            moof = assemble_moof([len(probe) + mdat_hdr_len])

    mdat = largesize_box(b"mdat", bytes(mdat_payload)) if use_largesize_mdat else box(b"mdat", bytes(mdat_payload))
    return moof + mdat


def main() -> None:
    crate_dir = Path(__file__).resolve().parent.parent
    fix_dir = crate_dir / "fixtures"
    fix_dir.mkdir(parents=True, exist_ok=True)

    key_hex = "00112233445566778899aabbccddeeff"
    key = bytes.fromhex(key_hex)

    # 1. Standard Apple Music 8-byte IV fMP4 (4 fragments x 32 samples)
    f1_parts = [make_ftyp(b"mp42", [b"mp41", b"mp42", b"iso5"]), make_moov(version=0, entry_fourcc=b"enca", iv_size=8)]
    for seq in range(1, 5):
        sizes = [180 + ((seq * 13 + i * 7) % 140) for i in range(32)]
        durs = [1024] * 32
        f1_parts.append(make_fragment(key, seq, sizes, durs, iv_size=8))
    f1 = fix_dir / "apple_aac_8byte_iv.m4a"
    f1.write_bytes(b"".join(f1_parts))

    # 2. 16-byte IV + tfhd default_sample_size (no trun 0x200)
    f2_parts = [
        make_ftyp(b"mp41", [b"mp41", b"isom"]),
        make_moov(version=0, entry_fourcc=b"enca", iv_size=16, trex_desc_idx=1, trex_def_dur=1024, trex_def_size=256),
    ]
    for seq in range(1, 3):
        sizes = [256] * 24
        f2_parts.append(make_fragment(key, seq, sizes, None, iv_size=16, omit_trun_sizes=True))
    f2 = fix_dir / "apple_aac_16byte_iv_tfhd.m4a"
    f2.write_bytes(b"".join(f2_parts))

    # 3. Subsamples + enct + schm-first sinf + stss + extra fragment DRM boxes + implicit mdat offset
    f3_parts = [
        make_ftyp(b"iso5", [b"iso5", b"mp41"]),
        make_moov(version=0, entry_fourcc=b"enct", iv_size=8, schm_first=True, include_stss=True),
    ]
    for seq in range(1, 3):
        sizes = [120 + i * 5 for i in range(16)]
        durs = [1024] * 16
        f3_parts.append(
            make_fragment(key, seq, sizes, durs, iv_size=8, use_subsamples=True, omit_data_offset=True, extra_drm_boxes=True)
        )
    f3 = fix_dir / "subsamples_enct_stss.m4a"
    f3.write_bytes(b"".join(f3_parts))

    # 4. Version-1 64-bit durations + multi-trun + largesize mdat + varied durations (stts RLE)
    f4_ftyp = make_ftyp(b"mp42", [b"mp42", b"iso5"])
    f4_moov = make_moov(version=1, entry_fourcc=b"enca", iv_size=8, include_pssh=False)
    moof1_off = len(f4_ftyp) + len(f4_moov)
    frag4_1 = make_fragment(
        key, 1, [200] * 16, [1024] * 8 + [2048] * 8, iv_size=8, multi_trun=True, use_largesize_mdat=True, base_data_offset=moof1_off
    )
    moof2_off = moof1_off + len(frag4_1)
    frag4_2 = make_fragment(
        key, 2, [220] * 10, [1024] * 4 + [512] * 6, iv_size=8, multi_trun=True, use_largesize_mdat=True, base_data_offset=moof2_off
    )
    f4 = fix_dir / "v1_64bit_multi_trun_largesize.m4a"
    f4.write_bytes(f4_ftyp + f4_moov + frag4_1 + frag4_2)

    # 5. Plain MP4 with pssh and no moof (remux -> null, decrypt -> 0 samples error)
    f5 = fix_dir / "plain_mp4_no_moof.m4a"
    f5.write_bytes(
        make_ftyp(b"mp42", [b"mp41", b"mp42"])
        + make_moov(version=0, entry_fourcc=b"mp4a", include_sinf=False, include_pssh=True, include_mvex=False)
        + box(b"mdat", b"\x21" * 256)
    )

    # 6. Realistic benchmark fixture (~180 KB, 10 fragments x 64 samples = 640 samples)
    f6_parts = [make_ftyp(b"mp42", [b"mp41", b"mp42", b"iso5"]), make_moov(version=0, entry_fourcc=b"enca", iv_size=8)]
    for seq in range(1, 11):
        sizes = [240 + ((seq * 19 + i * 11) % 80) for i in range(64)]
        durs = [1024] * 64
        f6_parts.append(make_fragment(key, seq, sizes, durs, iv_size=8))
    f6 = fix_dir / "bench_track.m4a"
    f6.write_bytes(b"".join(f6_parts))

    # 7. Version-1 64-bit durations + multi-trun + largesize mdat (relative offsets -> remuxed=true!)
    f7_parts = [
        make_ftyp(b"mp42", [b"mp42", b"iso5"]),
        make_moov(version=1, entry_fourcc=b"enca", iv_size=8, include_pssh=False),
        make_fragment(key, 1, [200] * 16, [1024] * 8 + [2048] * 8, iv_size=8, multi_trun=True, use_largesize_mdat=True),
        make_fragment(key, 2, [220] * 10, [1024] * 4 + [512] * 6, iv_size=8, multi_trun=True, use_largesize_mdat=True),
    ]
    f7 = fix_dir / "v1_64bit_remuxable.m4a"
    f7.write_bytes(b"".join(f7_parts))

    def p(path: Path) -> str:
        return str(path.resolve()).replace("\\", "/")

    # NIST SP 800-38A F.5.1 AES-128-CTR official test vector
    nist_key = "2b7e151628aed2a6abf7158809cf4f3c"
    nist_iv = "f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
    nist_ct = (
        "874d6191b620e3261bef6864990db6ce"
        "9806f66b7970fdff8617187bb9fffdff"
        "5ae4df3edbd5d35e5b4f09020db03eab"
        "1e031dda2fbe03d1792170a0f3009cee"
    )

    cases = [
        # expandIvHex
        {"fn": "expandIvHex", "args": [""]},
        {"fn": "expandIvHex", "args": ["01020304"]},
        {"fn": "expandIvHex", "args": ["0102030405060708"]},
        {"fn": "expandIvHex", "args": ["0102030405060708AABBCCDDEEFF1122"]},
        {"fn": "expandIvHex", "args": ["  DeAdBeEf00112233  "]},
        {"fn": "expandIvHex", "args": ["abc"]},
        {"fn": "expandIvHex", "args": ["zzzz"]},
        # decryptAesCtrHex
        {"fn": "decryptAesCtrHex", "args": [nist_key, nist_iv, nist_ct]},
        {"fn": "decryptAesCtrHex", "args": [nist_key, nist_iv, ""]},
        {"fn": "decryptAesCtrHex", "args": [nist_key, nist_iv, "87"]},
        {"fn": "decryptAesCtrHex", "args": [nist_key, nist_iv, "874d6191b620e3261bef6864990db6"]},
        {"fn": "decryptAesCtrHex", "args": [nist_key, nist_iv, "874d6191b620e3261bef6864990db6ce98"]},
        # Counter wraparound across 0xffffffffffffffffffffffffffffffff -> 0
        {"fn": "decryptAesCtrHex", "args": [key_hex, "ffffffffffffffffffffffffffffffff", "00" * 40]},
        # Error cases for decryptAesCtrHex
        {"fn": "decryptAesCtrHex", "args": ["0011", nist_iv, "00"]},
        {"fn": "decryptAesCtrHex", "args": [nist_key, "0011", "00"]},
        {"fn": "decryptAesCtrHex", "args": ["zz" * 16, nist_iv, "00"]},
        {"fn": "decryptAesCtrHex", "args": [nist_key, nist_iv, "0"]},
        # decryptSongFile happy paths (1 worker & 4 workers, remux true & false)
        {"fn": "decryptSongFile", "args": [key_hex, p(f1), "out_f1_remux_w1.m4a", 1, True]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f1), "out_f1_remux_w4.m4a", 4, True]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f1), "out_f1_fmp4.m4a", 2, False]},
        {"fn": "decryptSongFile", "args": [key_hex.upper(), p(f2), "out_f2_remux.m4a", 4, True]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f2), "out_f2_fmp4.m4a", 1, False]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f3), "out_f3_remux.m4a", 4, True]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f3), "out_f3_fmp4.m4a", 1, False]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f4), "out_f4_remux.m4a", 4, True]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f4), "out_f4_fmp4.m4a", 1, False]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f7), "out_f7_v1_remux.m4a", 4, True]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f6), "out_f6_bench.m4a", 4, True]},
        # decryptSongFile error cases
        {"fn": "decryptSongFile", "args": ["1234", p(f1), "err.m4a", 1, True]},
        {"fn": "decryptSongFile", "args": ["zz" * 16, p(f1), "err.m4a", 1, True]},
        {"fn": "decryptSongFile", "args": [key_hex, "", "err.m4a", 1, True]},
        {"fn": "decryptSongFile", "args": [key_hex, "nonexistent_fixture_999.m4a", "err.m4a", 1, True]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f1), "", 1, True]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f1), "bad\u0000out.m4a", 1, True]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f1), ".", 1, True]},
        {"fn": "decryptSongFile", "args": [key_hex, p(f5), "err_no_moof.m4a", 1, True]},
        # cleanAndRemuxFile happy & error paths
        {"fn": "cleanAndRemuxFile", "args": [p(f1), "clean_f1_remux.m4a", True]},
        {"fn": "cleanAndRemuxFile", "args": [p(f1), "clean_f1_fmp4.m4a", False]},
        {"fn": "cleanAndRemuxFile", "args": [p(f3), "clean_f3_remux.m4a", True]},
        {"fn": "cleanAndRemuxFile", "args": [p(f4), "clean_f4_remux.m4a", True]},
        {"fn": "cleanAndRemuxFile", "args": [p(f7), "clean_f7_v1_remux.m4a", True]},
        {"fn": "cleanAndRemuxFile", "args": [p(f5), "clean_f5_plain.m4a", True]},
        {"fn": "cleanAndRemuxFile", "args": ["", "err.m4a", True]},
        {"fn": "cleanAndRemuxFile", "args": ["missing_file_999.m4a", "err.m4a", True]},
        {"fn": "cleanAndRemuxFile", "args": [p(f5), "", True]},
        {"fn": "cleanAndRemuxFile", "args": [p(f5), ".", True]},
    ]

    inputs_path = crate_dir / "inputs.jsonl"
    with inputs_path.open("w", encoding="utf-8", newline="\n") as fh:
        for c in cases:
            fh.write(json.dumps(c, ensure_ascii=False) + "\n")

    print(f"Generated 6 fixtures in {fix_dir} and {len(cases)} cases in {inputs_path}")
    for f in [f1, f2, f3, f4, f5, f6]:
        print(f"  {f.name}: {f.stat().st_size} bytes")


if __name__ == "__main__":
    main()

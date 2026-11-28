//! The Rust port of `src/main/java/com/applemusic/android/decrypt/`.
//!
//! Full WristAm song decryption pipeline:
//! - CENC (ISO/IEC 23001-7) per-sample / subsample AES-128-CTR decryption
//! - MP4 DRM header stripping (`pssh`, `sinf`/`enca`/`enct`, `trex`, fragment `senc`/`saiz`/...)
//! - Fragmented MP4 (fMP4) to standard seekable MP4 remuxing
//! - `ftyp` normalization + atomic file write + SHA-256 verification digest

#![forbid(unsafe_code)]

mod cenc;
mod cleaner;
mod mp4;
mod remuxer;

use std::fs::{self, File};
use std::io::Write;
use std::path::Path;

use sha2::{Digest, Sha256};

/// Port of `expandIvHex` (`src/main/java/com/applemusic/android/decrypt/SongDecryptor.kt:22`).
pub fn expand_iv_hex(iv_hex: String) -> Result<String, String> {
    let raw = decode_hex_strict(&iv_hex, "ivHex")?;
    Ok(to_hex(&cenc::expand_iv(&raw)))
}

/// Port of `decryptAesCtrHex` (`src/main/java/com/applemusic/android/decrypt/SongDecryptor.kt:31`).
pub fn decrypt_aes_ctr_hex(
    key_hex: String,
    iv_hex: String,
    data_hex: String,
) -> Result<String, String> {
    let key = decode_hex_fixed16(&key_hex, "keyHex")?;
    let iv = decode_hex_fixed16(&iv_hex, "ivHex")?;
    let data = decode_hex_strict(&data_hex, "dataHex")?;
    Ok(to_hex(&cenc::aes_ctr_decrypt(&key, &iv, &data)))
}

/// Port of `decryptSongFile` (`src/main/java/com/applemusic/android/decrypt/SongDecryptor.kt:56`).
pub fn decrypt_song_file(
    key_hex: String,
    input_path: String,
    output_path: String,
    workers: i64,
    remux: bool,
) -> Result<String, String> {
    let key = decode_hex_fixed16(&key_hex, "keyHex")?;
    let mut data = read_input_file(&input_path)?;
    validate_output_path(&output_path)?;

    let worker_count = workers.clamp(1, 8) as usize;
    let stats = cenc::decrypt_whole_file(&key, &mut data, worker_count);
    if stats.samples == 0 {
        return Err("IllegalStateException: No encrypted audio samples decrypted".into());
    }

    let cleaned = cleaner::strip_drm_headers(data);
    let (mut final_bytes, did_remux) = if remux {
        match remuxer::remux(&cleaned) {
            Some(remuxed) => (remuxed, true),
            None => (cleaned, false),
        }
    } else {
        (cleaned, false)
    };
    cleaner::normalize_ftyp(&mut final_bytes);
    write_file_atomic(&output_path, &final_bytes)?;

    let sha = sha256_hex(&final_bytes);
    Ok(format!(
        "fragments={}|samples={}|decBytes={}|outBytes={}|remuxed={}|sha256={}",
        stats.fragments,
        stats.samples,
        stats.bytes,
        final_bytes.len(),
        did_remux,
        sha
    ))
}

/// Port of `cleanAndRemuxFile` (`src/main/java/com/applemusic/android/decrypt/SongDecryptor.kt:92`).
pub fn clean_and_remux_file(
    input_path: String,
    output_path: String,
    remux: bool,
) -> Result<String, String> {
    let data = read_input_file(&input_path)?;
    validate_output_path(&output_path)?;

    let cleaned = cleaner::strip_drm_headers(data);
    let (mut final_bytes, did_remux) = if remux {
        match remuxer::remux(&cleaned) {
            Some(remuxed) => (remuxed, true),
            None => (cleaned, false),
        }
    } else {
        (cleaned, false)
    };
    cleaner::normalize_ftyp(&mut final_bytes);
    write_file_atomic(&output_path, &final_bytes)?;

    let sha = sha256_hex(&final_bytes);
    Ok(format!(
        "outBytes={}|remuxed={}|sha256={}",
        final_bytes.len(),
        did_remux,
        sha
    ))
}

fn kotlin_is_blank(s: &str) -> bool {
    s.chars().all(is_java_whitespace)
}

/// Matches `java.lang.Character.isWhitespace` (used by Kotlin `Char.isWhitespace` / `String.isBlank`).
fn is_java_whitespace(c: char) -> bool {
    matches!(
        c,
        '\u{0009}'..='\u{000D}'
            | '\u{001C}'..='\u{0020}'
            | '\u{1680}'
            | '\u{2000}'..='\u{2006}'
            | '\u{2008}'..='\u{200A}'
            | '\u{2028}'
            | '\u{2029}'
            | '\u{205F}'
            | '\u{3000}'
    )
}

/// Matches Kotlin `String.trim()` (trims chars with `isWhitespace()`, which includes Java whitespace).
fn kotlin_trim(s: &str) -> &str {
    s.trim_matches(is_java_whitespace)
}

fn decode_hex_strict(hex: &str, label: &str) -> Result<Vec<u8>, String> {
    let clean = kotlin_trim(hex);
    let bytes = clean.as_bytes();
    if !bytes.len().is_multiple_of(2) {
        return Err(format!(
            "IllegalArgumentException: {label} must have even hex length"
        ));
    }
    let mut out = Vec::with_capacity(bytes.len() / 2);
    for pair in bytes.as_chunks::<2>().0 {
        let (Some(hi), Some(lo)) = (hex_nibble(pair[0]), hex_nibble(pair[1])) else {
            return Err(format!(
                "IllegalArgumentException: {label} contains invalid hex characters"
            ));
        };
        out.push((hi << 4) | lo);
    }
    Ok(out)
}

fn decode_hex_fixed16(hex: &str, label: &str) -> Result<[u8; 16], String> {
    let raw = decode_hex_strict(hex, label)?;
    <[u8; 16]>::try_from(raw.as_slice())
        .map_err(|_| format!("IllegalArgumentException: {label} must be 16 bytes (32 hex chars)"))
}

#[inline]
fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn to_hex(data: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(data.len() * 2);
    for &b in data {
        out.push(char::from(DIGITS[(b >> 4) as usize]));
        out.push(char::from(DIGITS[(b & 0x0F) as usize]));
    }
    out
}

fn sha256_hex(data: &[u8]) -> String {
    let digest = Sha256::digest(data);
    to_hex(&digest)
}

fn read_input_file(input_path: &str) -> Result<Vec<u8>, String> {
    if kotlin_is_blank(input_path) {
        return Err("IllegalArgumentException: inputPath must not be blank".into());
    }
    if input_path.contains('\0') {
        return Err(format!(
            "IllegalArgumentException: Input file not found: {input_path}"
        ));
    }
    let path = Path::new(input_path);
    if !path.is_file() {
        return Err(format!(
            "IllegalArgumentException: Input file not found: {input_path}"
        ));
    }
    fs::read(path).map_err(|e| format!("RuntimeException: Failed to read input file: {e}"))
}

fn validate_output_path(output_path: &str) -> Result<(), String> {
    if kotlin_is_blank(output_path) {
        return Err("IllegalArgumentException: outputPath must not be blank".into());
    }
    if output_path.contains('\0') {
        return Err("IllegalArgumentException: outputPath contains NUL character".into());
    }
    if Path::new(output_path).is_dir() {
        return Err(format!(
            "IllegalArgumentException: outputPath is a directory: {output_path}"
        ));
    }
    Ok(())
}

fn write_file_atomic(path: &str, data: &[u8]) -> Result<(), String> {
    let target = Path::new(path);
    if let Some(parent) = target.parent()
        && !parent.as_os_str().is_empty()
    {
        fs::create_dir_all(parent)
            .map_err(|e| format!("RuntimeException: Failed to write output file: {e}"))?;
    }
    let tmp_path_string = format!("{path}.part");
    let tmp = Path::new(&tmp_path_string);

    let write_res = (|| -> std::io::Result<()> {
        let mut f = File::create(tmp)?;
        f.write_all(data)?;
        let _ = f.sync_data();
        drop(f);
        if fs::rename(tmp, target).is_err() {
            if let Err(copy_err) = fs::copy(tmp, target) {
                let _ = fs::remove_file(target);
                let _ = fs::remove_file(tmp);
                return Err(copy_err);
            }
            let _ = fs::remove_file(tmp);
        }
        Ok(())
    })();

    if let Err(e) = write_res {
        let _ = fs::remove_file(tmp);
        return Err(format!(
            "RuntimeException: Failed to write output file: {e}"
        ));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn expand_iv_pads_and_truncates_to_eight_bytes() {
        assert_eq!(
            expand_iv_hex(String::new()).unwrap(),
            "00000000000000000000000000000000"
        );
        assert_eq!(
            expand_iv_hex("01020304".into()).unwrap(),
            "01020304000000000000000000000000"
        );
        assert_eq!(
            expand_iv_hex("0102030405060708aabbccddeeff1122".into()).unwrap(),
            "01020304050607080000000000000000"
        );
        assert!(expand_iv_hex("abc".into()).is_err());
        assert!(expand_iv_hex("zzzz".into()).is_err());
    }

    #[test]
    fn aes_ctr_matches_nist_sp_800_38a_vector() {
        let key = "2b7e151628aed2a6abf7158809cf4f3c";
        let iv = "f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff";
        let ct = concat!(
            "874d6191b620e3261bef6864990db6ce",
            "9806f66b7970fdff8617187bb9fffdff",
            "5ae4df3edbd5d35e5b4f09020db03eab",
            "1e031dda2fbe03d1792170a0f3009cee"
        );
        let expected_pt = concat!(
            "6bc1bee22e409f96e93d7e117393172a",
            "ae2d8a571e03ac9c9eb76fac45af8e51",
            "30c81c46a35ce411e5fbc1191a0a52ef",
            "f69f2445df4f9b17ad2b417be66c3710"
        );
        assert_eq!(
            decrypt_aes_ctr_hex(key.into(), iv.into(), ct.into()).unwrap(),
            expected_pt
        );
        assert_eq!(
            decrypt_aes_ctr_hex(key.into(), iv.into(), String::new()).unwrap(),
            ""
        );
        assert!(decrypt_aes_ctr_hex("00".into(), iv.into(), "00".into()).is_err());
        assert!(decrypt_aes_ctr_hex(key.into(), "00".into(), "00".into()).is_err());
    }

    #[test]
    fn ftyp_normalization_matches_kotlin_rules() {
        let mut buf = Vec::new();
        buf.extend_from_slice(&28u32.to_be_bytes());
        buf.extend_from_slice(b"ftypmp42");
        buf.extend_from_slice(&0u32.to_be_bytes());
        buf.extend_from_slice(b"mp41mp42iso5");
        cleaner::normalize_ftyp(&mut buf);
        assert_eq!(&buf[8..12], b"iso5");
        assert_eq!(&buf[16..20], b"iso5");
        assert_eq!(&buf[20..24], b"isom");
        assert_eq!(&buf[24..28], b"iso5");
    }

    #[test]
    fn decrypt_song_file_rejects_invalid_arguments() {
        assert!(
            decrypt_song_file("00".into(), "a".into(), "b".into(), 1, true)
                .unwrap_err()
                .starts_with("IllegalArgumentException:")
        );
        assert!(
            decrypt_song_file(
                "00112233445566778899aabbccddeeff".into(),
                "".into(),
                "b".into(),
                1,
                true
            )
            .unwrap_err()
            .starts_with("IllegalArgumentException:")
        );
    }

    #[test]
    fn decrypt_fixture_roundtrip_end_to_end() {
        let fixture = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("fixtures")
            .join("apple_aac_8byte_iv.m4a");
        if !fixture.is_file() {
            return;
        }
        let out =
            std::env::temp_dir().join(format!("song-decrypt-rs-unit-{}.m4a", std::process::id()));
        let summary = decrypt_song_file(
            "00112233445566778899aabbccddeeff".into(),
            fixture.to_string_lossy().into_owned(),
            out.to_string_lossy().into_owned(),
            4,
            true,
        )
        .unwrap();
        assert!(summary.contains("fragments=4|samples=128|decBytes=32128|"));
        assert!(summary.contains("|remuxed=true|"));
        let bytes = fs::read(&out).unwrap();
        assert_eq!(&bytes[4..12], b"ftypiso5");
        assert!(
            !bytes
                .windows(4)
                .any(|w| w == b"pssh" || w == b"sinf" || w == b"enca")
        );
        let _ = fs::remove_file(&out);
    }
}

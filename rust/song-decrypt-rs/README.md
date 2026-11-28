# song-decrypt-rs

Rust port of WristAm's song decryption and MP4 post-processing pipeline (`decrypt-core/src/main/java/com/applemusic/android/decrypt/`), generated and verified with [rust-anything](https://github.com/erkamyaman/rust-anything).

## Scope

- CENC (ISO/IEC 23001-7) per-sample / subsample AES-128-CTR decryption (`src/port/cenc.rs`)
- MP4 DRM header stripping: `pssh`, `sinf` / `enca` / `enct`, `trex` defaults, fragment `senc`/`saiz`/`saio`/`sdtp`/`sgpd`/`sbgp`, `ftyp` normalization (`src/port/cleaner.rs`)
- Fragmented MP4 (fMP4) to standard seekable MP4 remuxing (`src/port/remuxer.rs`)
- Zero `unsafe` in ported code (`#![forbid(unsafe_code)]`)

## Exported Typed-JNI Functions

- `expandIvHex` (`SongDecryptor.kt:22`)
- `decryptAesCtrHex` (`SongDecryptor.kt:31`)
- `decryptSongFile` (`SongDecryptor.kt:56`)
- `cleanAndRemuxFile` (`SongDecryptor.kt:92`)

## Verification Loop (`rust-anything`)

```sh
# 1. Regenerate deterministic CENC/fMP4 test fixtures & inputs.jsonl
python3 rust/song-decrypt-rs/scripts/generate_fixtures.py

# 2. Record golden behavior from the Kotlin reference implementation (:decrypt-core)
rust-anything record rust/song-decrypt-rs --count 40 --inputs rust/song-decrypt-rs/inputs.jsonl

# 3. Build host library, diff against Kotlin, benchmark, and run full gate
rust-anything build rust/song-decrypt-rs
rust-anything diff rust/song-decrypt-rs
rust-anything bench rust/song-decrypt-rs
rust-anything gate rust/song-decrypt-rs
```

## Android Multi-ABI JNI Builds

Libraries target Android API 26+ with 16 KB ELF page alignment (`-Wl,-z,max-page-size=16384`) and are installed into `shared/src/main/jniLibs/<abi>/libsong_decrypt_rs.so`.

### Linux / macOS / CI

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
rust-anything build rust/song-decrypt-rs \
  --profile android \
  --api 26 \
  --abi arm64-v8a \
  --abi armeabi-v7a \
  --abi x86_64 \
  --jni-libs shared/src/main/jniLibs
```

### Windows

`rust-anything 5.0.2`'s Android profile invokes `*-clang` without `.cmd` on Windows; use the helper script that runs the identical NDK build, JNI symbol check (`llvm-nm`), and 16 KB alignment check (`llvm-readelf`):

```powershell
.\rust\song-decrypt-rs\scripts\build-android.ps1
```

## Runtime Integration

`:shared` calls the generated `rustanything.SongDecryptRsNative` via `com.applemusic.android.decrypt.NativeSongDecryptor` (used by `AppleDownloader.downloadSong`) and automatically falls back to `:decrypt-core`'s Kotlin `SongDecryptor` on API < 26 or if the native library cannot be loaded.

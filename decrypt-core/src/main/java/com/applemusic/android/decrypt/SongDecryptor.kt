package com.applemusic.android.decrypt

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Pure-Kotlin entry point for WristAm's song decryption + MP4 cleanup + fMP4 remux pipeline.
 *
 * Designed as the rust-anything bridge unit:
 * - Zero Android SDK imports (runs identically on desktop JVM and Android ART)
 * - Typed JNI signatures (String / Int / Boolean) for zero-JSON native calls and zero large
 *   ByteArray copying across JNI on Wear OS
 * - Returns output metadata including SHA-256 of the output file so `rust-anything diff`
 *   proves bit-for-bit identical output bytes between Kotlin and Rust.
 */
object SongDecryptor {

    /**
     * Expands a hex-encoded CENC IV to a 16-byte big-endian AES-CTR counter (first 8 bytes + 8 zeros).
     */
    @JvmStatic
    fun expandIvHex(ivHex: String): String {
        val raw = ByteUtil.decodeHexStrict(ivHex, "ivHex")
        return ByteUtil.toHex(CencDecryptorCore.expandIv(raw))
    }

    /**
     * Decrypts a hex-encoded payload with AES-128-CTR and returns lowercase hex plaintext.
     */
    @JvmStatic
    fun decryptAesCtrHex(keyHex: String, ivHex: String, dataHex: String): String {
        val key = ByteUtil.decodeHexStrict(keyHex, "keyHex")
        if (key.size != 16) {
            throw IllegalArgumentException("keyHex must be 16 bytes (32 hex chars)")
        }
        val iv = ByteUtil.decodeHexStrict(ivHex, "ivHex")
        if (iv.size != 16) {
            throw IllegalArgumentException("ivHex must be 16 bytes (32 hex chars)")
        }
        val data = ByteUtil.decodeHexStrict(dataHex, "dataHex")
        return ByteUtil.toHex(AesCtrCore.decrypt(key, iv, data))
    }

    /**
     * Full song post-download decryption pipeline on disk:
     *   1. Read encrypted fMP4 from [inputPath]
     *   2. CENC AES-128-CTR per-sample/subsample decryption
     *   3. Strip DRM headers (`pssh`, `sinf`/`enca`->`mp4a`, bad `trex`, fragment `senc`/`saiz`/...)
     *   4. Remux fMP4 -> standard seekable MP4 when [remux] is true (falls back to cleaned fMP4)
     *   5. Normalize `ftyp` major/compatible brands to `iso5`/`isom`
     *   6. Atomically write output to [outputPath]
     *
     * @return summary string: `fragments=<n>|samples=<n>|decBytes=<n>|outBytes=<n>|remuxed=<bool>|sha256=<hex>`
     */
    @JvmStatic
    fun decryptSongFile(
        keyHex: String,
        inputPath: String,
        outputPath: String,
        workers: Int,
        remux: Boolean
    ): String {
        val key = ByteUtil.decodeHexStrict(keyHex, "keyHex")
        if (key.size != 16) {
            throw IllegalArgumentException("keyHex must be 16 bytes (32 hex chars)")
        }
        val data = readInputFile(inputPath)
        validateOutputPath(outputPath)

        val stats = CencDecryptorCore.decryptWholeFile(key, data, workers)
        if (stats.samples == 0) {
            throw IllegalStateException("No encrypted audio samples decrypted")
        }

        val cleaned = Mp4CleanerCore.stripDrmHeaders(data)
        val remuxed = if (remux) Mp4RemuxerCore.remux(cleaned) else null
        val finalBytes = remuxed ?: cleaned
        Mp4CleanerCore.normalizeFtyp(finalBytes)
        writeFileAtomic(outputPath, finalBytes)

        val sha = sha256Hex(finalBytes)
        return "fragments=${stats.fragments}|samples=${stats.samples}|decBytes=${stats.bytes}|" +
            "outBytes=${finalBytes.size}|remuxed=${remuxed != null}|sha256=$sha"
    }

    /**
     * Strips DRM headers, optionally remuxes fMP4 to standard MP4, and normalizes `ftyp`.
     *
     * @return summary string: `outBytes=<n>|remuxed=<bool>|sha256=<hex>`
     */
    @JvmStatic
    fun cleanAndRemuxFile(
        inputPath: String,
        outputPath: String,
        remux: Boolean
    ): String {
        val data = readInputFile(inputPath)
        validateOutputPath(outputPath)

        val cleaned = Mp4CleanerCore.stripDrmHeaders(data)
        val remuxed = if (remux) Mp4RemuxerCore.remux(cleaned) else null
        val finalBytes = remuxed ?: cleaned
        Mp4CleanerCore.normalizeFtyp(finalBytes)
        writeFileAtomic(outputPath, finalBytes)

        val sha = sha256Hex(finalBytes)
        return "outBytes=${finalBytes.size}|remuxed=${remuxed != null}|sha256=$sha"
    }

    private fun readInputFile(inputPath: String): ByteArray {
        if (inputPath.isBlank()) {
            throw IllegalArgumentException("inputPath must not be blank")
        }
        val file = File(inputPath)
        if (!file.isFile) {
            throw IllegalArgumentException("Input file not found: $inputPath")
        }
        return try {
            file.readBytes()
        } catch (e: Throwable) {
            throw RuntimeException("Failed to read input file: ${e.message}", e)
        }
    }

    private fun validateOutputPath(outputPath: String) {
        if (outputPath.isBlank()) {
            throw IllegalArgumentException("outputPath must not be blank")
        }
        if (outputPath.indexOf('\u0000') >= 0) {
            throw IllegalArgumentException("outputPath contains NUL character")
        }
        val file = File(outputPath)
        if (file.isDirectory) {
            throw IllegalArgumentException("outputPath is a directory: $outputPath")
        }
    }

    private fun writeFileAtomic(path: String, data: ByteArray) {
        val target = File(path)
        target.parentFile?.mkdirs()
        val tmp = File("$path.part")
        try {
            RandomAccessFile(tmp, "rw").use { raf ->
                raf.setLength(0)
                raf.write(data)
                try {
                    raf.fd.sync()
                } catch (_: Throwable) {
                }
            }
            if (!tmp.renameTo(target)) {
                try {
                    tmp.copyTo(target, overwrite = true)
                } catch (t: Throwable) {
                    try {
                        target.delete()
                    } catch (_: Throwable) {
                    }
                    throw t
                } finally {
                    tmp.delete()
                }
            }
        } catch (e: Throwable) {
            try {
                tmp.delete()
            } catch (_: Throwable) {
            }
            throw RuntimeException("Failed to write output file: ${e.message}", e)
        }
    }

    private fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return ByteUtil.toHex(digest)
    }
}

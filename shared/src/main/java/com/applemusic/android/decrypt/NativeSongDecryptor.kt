package com.applemusic.android.decrypt

import android.os.Build
import com.applemusic.android.util.Logx

/**
 * Runtime facade over the `rust-anything`-generated JNI bridge (`libsong_decrypt_rs.so`),
 * with automatic fallback to the pure-Kotlin reference implementation in `:decrypt-core`.
 */
object NativeSongDecryptor {

    private const val TAG = "NativeSongDecryptor"

    data class DecryptResult(
        val fragments: Int,
        val samples: Int,
        val decryptedBytes: Long,
        val outputBytes: Int,
        val remuxed: Boolean,
        val sha256: String,
        val engine: String
    )

    @Volatile
    var preferNative: Boolean = true

    @Volatile
    var lastEngine: String = ""

    private val nativeReady: Boolean by lazy {
        if (Build.VERSION.SDK_INT < 26) {
            Logx.i(TAG, "API ${Build.VERSION.SDK_INT} < 26, using Kotlin fallback")
            return@lazy false
        }
        try {
            val check = rustanything.SongDecryptRsNative.call_expandIvHex("0102030405060708")
            val ok = check == "01020304050607080000000000000000"
            if (ok) {
                Logx.i(TAG, "Rust JNI song_decrypt_rs loaded and verified")
            } else {
                Logx.w(TAG, "Rust JNI self-check unexpected result: $check")
            }
            ok
        } catch (t: Throwable) {
            Logx.w(TAG, "Rust JNI unavailable, falling back to Kotlin: ${t.message}")
            false
        }
    }

    fun isNativeAvailable(): Boolean = preferNative && nativeReady

    /**
     * Runs CENC AES-128-CTR decryption + MP4 DRM header stripping + fMP4 remux + ftyp
     * normalization + atomic output write.
     */
    fun decryptSongFile(
        keyHex: String,
        inputPath: String,
        outputPath: String,
        workers: Int = 4,
        remux: Boolean = true
    ): DecryptResult {
        if (preferNative && nativeReady) {
            try {
                val summary = rustanything.SongDecryptRsNative.call_decryptSongFile(
                    keyHex,
                    inputPath,
                    outputPath,
                    workers,
                    remux
                )
                lastEngine = "rust-jni"
                return parseDecryptSummary(summary, "rust-jni")
            } catch (e: LinkageError) {
                Logx.w(TAG, "Rust JNI linkage error, falling back to Kotlin: ${e.message}")
            } catch (e: IllegalArgumentException) {
                throw e
            } catch (e: IllegalStateException) {
                throw e
            } catch (t: Throwable) {
                Logx.w(TAG, "Rust JNI call failed (${t.javaClass.simpleName}), retrying with Kotlin: ${t.message}")
            }
        }
        val summary = SongDecryptor.decryptSongFile(keyHex, inputPath, outputPath, workers, remux)
        lastEngine = "kotlin-fallback"
        return parseDecryptSummary(summary, "kotlin-fallback")
    }

    private fun parseDecryptSummary(summary: String, engine: String): DecryptResult {
        val map = HashMap<String, String>(8)
        for (part in summary.split('|')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                map[part.substring(0, eq)] = part.substring(eq + 1)
            }
        }
        return DecryptResult(
            fragments = map["fragments"]?.toIntOrNull() ?: 0,
            samples = map["samples"]?.toIntOrNull() ?: 0,
            decryptedBytes = map["decBytes"]?.toLongOrNull() ?: 0L,
            outputBytes = map["outBytes"]?.toIntOrNull() ?: 0,
            remuxed = map["remuxed"] == "true",
            sha256 = map["sha256"].orEmpty(),
            engine = engine
        )
    }
}

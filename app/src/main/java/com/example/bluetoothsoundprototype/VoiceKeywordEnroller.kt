package com.example.bluetoothsoundprototype

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import androidx.core.app.ActivityCompat
import kotlin.math.*

/**
 * Handles 3-sample voice enrollment for a keyword.
 * Extracts a normalized amplitude envelope (fingerprint) from each recording,
 * averages them, and stores the result for later DTW matching.
 */
class VoiceKeywordEnroller(private val context: Context) {

    companion object {
        const val SAMPLE_RATE       = 16000
        const val MAX_RECORD_MS     = 3000L   // max 3 seconds per sample
        const val FRAME_SIZE        = 512     // samples per frame
        const val REQUIRED_SAMPLES  = 3       // must record 3 times
        const val PREFS_NAME        = "voice_keywords"
    }

    // Collected fingerprints across the 3 recordings
    private val collectedFingerprints = mutableListOf<FloatArray>()

    @Volatile private var isRecording = false
    private var audioRecord: AudioRecord? = null

    // ── Callbacks ─────────────────────────────────────────────────────────────
    var onCountdownTick: ((recordingNumber: Int, totalRequired: Int) -> Unit)? = null
    var onRecordingDone: ((recordingNumber: Int) -> Unit)? = null
    var onEnrollmentComplete: ((keyword: String) -> Unit)? = null
    var onError: ((message: String) -> Unit)? = null

    // =========================================================================
    // Public API
    // =========================================================================

    /** Returns how many samples have been collected so far */
    val samplesCollected get() = collectedFingerprints.size

    /** Reset enrollment — start fresh */
    fun reset() {
        collectedFingerprints.clear()
        stopRecording()
    }

    /**
     * Record one sample. Call this up to REQUIRED_SAMPLES times.
     * When the 3rd sample is recorded, finalize() must be called with the keyword text.
     */
    fun recordOneSample(onDone: (sampleNumber: Int) -> Unit) {
        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            onError?.invoke("Microphone permission not granted")
            return
        }

        if (collectedFingerprints.size >= REQUIRED_SAMPLES) {
            onError?.invoke("Already collected $REQUIRED_SAMPLES samples")
            return
        }

        Thread {
            isRecording = true
            val bufferSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )

            audioRecord?.startRecording()

            val allSamples = mutableListOf<Short>()
            val buffer     = ShortArray(bufferSize)
            val startTime  = System.currentTimeMillis()

            // Record until silence OR max duration
            var silenceFrames = 0
            while (isRecording && System.currentTimeMillis() - startTime < MAX_RECORD_MS) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: 0
                if (read > 0) {
                    val frameMax = buffer.take(read).maxOfOrNull { abs(it.toInt()) } ?: 0
                    // Stop early if silence detected after at least 0.5s of audio
                    if (allSamples.size > SAMPLE_RATE / 2) {
                        if (frameMax < 800) silenceFrames++ else silenceFrames = 0
                        if (silenceFrames > 8) break   // ~8 silent frames = done speaking
                    }
                    for (i in 0 until read) allSamples.add(buffer[i])
                }
            }

            stopRecording()

            if (allSamples.size < SAMPLE_RATE / 4) {
                // Too short — probably not a real word
                onError?.invoke("Recording too short. Please speak clearly.")
                return@Thread
            }

            // Extract fingerprint from this recording
            val fingerprint = extractFingerprint(allSamples.toShortArray())
            collectedFingerprints.add(fingerprint)

            onDone(collectedFingerprints.size)

        }.start()
    }

    /**
     * After 3 samples are collected, call this to compute the averaged
     * fingerprint and save it under the given keyword label.
     */
    fun finalizeEnrollment(keyword: String) {
        if (collectedFingerprints.size < REQUIRED_SAMPLES) {
            onError?.invoke("Need $REQUIRED_SAMPLES samples, only have ${collectedFingerprints.size}")
            return
        }

        // Average all fingerprints — normalize length to shortest first
        val minLen    = collectedFingerprints.minOf { it.size }
        val averaged  = FloatArray(minLen) { i ->
            collectedFingerprints.sumOf { fp ->
                // Stretch/compress each fingerprint index to minLen
                val srcIdx = (i.toFloat() / minLen * fp.size).toInt().coerceIn(0, fp.size - 1)
                fp[srcIdx].toDouble()
            }.toFloat() / REQUIRED_SAMPLES
        }

        saveVoiceProfile(keyword.lowercase().trim(), averaged)
        collectedFingerprints.clear()
        onEnrollmentComplete?.invoke(keyword)
    }

    // =========================================================================
    // Fingerprint extraction — amplitude envelope per frame
    // =========================================================================

    /**
     * Splits audio into frames of FRAME_SIZE, computes RMS per frame,
     * applies pre-emphasis, and normalizes to [0,1].
     */
    private fun extractFingerprint(samples: ShortArray): FloatArray {
        // Pre-emphasis filter — boosts high frequencies (makes consonants clearer)
        val emphasized = FloatArray(samples.size)
        emphasized[0] = samples[0].toFloat()
        for (i in 1 until samples.size) {
            emphasized[i] = samples[i].toFloat() - 0.97f * samples[i - 1].toFloat()
        }

        // Compute RMS per frame
        val numFrames = emphasized.size / FRAME_SIZE
        val rms       = FloatArray(numFrames)
        for (f in 0 until numFrames) {
            var sum = 0.0
            for (i in 0 until FRAME_SIZE) {
                val v = emphasized[f * FRAME_SIZE + i].toDouble()
                sum += v * v
            }
            rms[f] = sqrt(sum / FRAME_SIZE).toFloat()
        }

        // Normalize to [0, 1]
        val maxRms = rms.maxOrNull()?.takeIf { it > 0 } ?: 1f
        return FloatArray(numFrames) { rms[it] / maxRms }
    }

    // =========================================================================
    // DTW matching — called during live detection
    // =========================================================================

    /**
     * Compare a live audio fingerprint against a saved voice profile.
     * Returns a similarity score between 0.0 (no match) and 1.0 (perfect).
     */
    fun matchScore(live: FloatArray, profile: FloatArray): Float {
        if (live.isEmpty() || profile.isEmpty()) return 0f

        val n = live.size
        val m = profile.size

        // DTW cost matrix
        val dtw = Array(n + 1) { FloatArray(m + 1) { Float.MAX_VALUE } }
        dtw[0][0] = 0f

        for (i in 1..n) {
            for (j in 1..m) {
                val cost = abs(live[i - 1] - profile[j - 1])
                dtw[i][j] = cost + minOf(
                    dtw[i - 1][j],
                    dtw[i][j - 1],
                    dtw[i - 1][j - 1]
                )
            }
        }

        // Normalize DTW distance → similarity score
        val dtwDistance   = dtw[n][m] / (n + m)
        val similarity    = 1f / (1f + dtwDistance)
        return similarity
    }

    /**
     * Extract fingerprint from a live ByteArray buffer (from AudioRecord).
     * Used during real-time detection.
     */
    fun extractFingerprintFromBytes(buffer: ByteArray, read: Int): FloatArray {
        val shorts = ShortArray(read / 2)
        for (i in shorts.indices) {
            shorts[i] = ((buffer[i * 2 + 1].toInt() shl 8) or
                    (buffer[i * 2].toInt() and 0xFF)).toShort()
        }
        return extractFingerprint(shorts)
    }

    // =========================================================================
    // Persistence — save / load voice profiles
    // =========================================================================

    fun saveVoiceProfile(keyword: String, fingerprint: FloatArray) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Store as comma-separated floats
        val encoded = fingerprint.joinToString(",")
        prefs.edit().putString("vp_$keyword", encoded).apply()
    }

    fun loadVoiceProfile(keyword: String): FloatArray? {
        val prefs   = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val encoded = prefs.getString("vp_${keyword.lowercase().trim()}", null) ?: return null
        return encoded.split(",").mapNotNull { it.toFloatOrNull() }.toFloatArray()
            .takeIf { it.isNotEmpty() }
    }

    fun deleteVoiceProfile(keyword: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove("vp_${keyword.lowercase().trim()}").apply()
    }

    fun getAllVoiceEnrolledKeywords(): List<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.all.keys
            .filter { it.startsWith("vp_") }
            .map { it.removePrefix("vp_") }
    }

    fun hasVoiceProfile(keyword: String): Boolean =
        loadVoiceProfile(keyword) != null

    // =========================================================================
    // Internal helpers
    // =========================================================================

    private fun stopRecording() {
        isRecording = false
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
    }
}
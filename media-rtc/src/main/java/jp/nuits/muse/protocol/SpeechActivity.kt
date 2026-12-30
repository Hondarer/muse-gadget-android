package jp.nuits.muse.protocol

import kotlin.math.roundToInt
import kotlin.math.sqrt

// Only controls call timeouts. Never discard quiet PCM based on this estimate.
internal class SpeechActivity {
    companion object {
        internal const val BASE_SPEECH_RMS = 120
        internal const val QUIET_BOOSTED_RMS = 320
        internal const val QUIET_MIN_RAW_RMS = 55.0
        private const val QUIET_MIN_DIFF_RATIO = 0.145
        private const val QUIET_MAX_DIFF_RATIO = 0.85
        private const val QUIET_MIN_VOICING = 0.58
        private const val PRE_EMPHASIS = 0.95
        private const val MIN_PITCH_LAG_8K = 6
        private const val MAX_PITCH_LAG_8K = 80

        internal fun normalizeScale(autoGainScale: Double): Double =
            if (autoGainScale.isFinite() && autoGainScale > 1.0) autoGainScale else 1.0

        internal fun thresholdFor(autoGainScale: Double): Int {
            val scale = normalizeScale(autoGainScale)
            return (BASE_SPEECH_RMS * scale).roundToInt()
        }

        /**
         * Identifies auto-gain-boosted quiet voiced speech below the unboosted 120 RMS floor while
         * rejecting broadband/pink/brown ambient noise (low pre-emphasized periodicity) and
         * low-frequency tonal hum <= 450 Hz (low normalized first-difference ratio).
         */
        internal fun isQuietVoicedSpeech(
            pcm: ByteArray,
            sampleRateHz: Int,
            rms: Int,
            autoGainScale: Double,
        ): Boolean {
            val scale = normalizeScale(autoGainScale)
            if (scale <= 1.0 || rms < QUIET_BOOSTED_RMS) return false
            if (rms / scale < QUIET_MIN_RAW_RMS) return false
            val totalSamples = pcm.size / 2
            val step24k = when (sampleRateHz) {
                24000 -> 1
                48000 -> 2
                else -> return false
            }
            val n24 = totalSamples / step24k
            if (n24 < 60) return false // need >= 20 samples at 8 kHz for pitch autocorrelation

            // Compute 24 kHz equivalent samples, RMS, first-difference ratio, and 3x decimated 8 kHz signal.
            var sumSq = 0.0
            var diffSq = 0.0
            var prev24 = 0.0
            val n8 = n24 / 3
            val d8 = DoubleArray(n8)
            var acc8 = 0.0
            var idx8 = 0
            for (i in 0 until n24) {
                val s24 = if (step24k == 1) {
                    val b = i * 2
                    ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort().toDouble()
                } else {
                    val b0 = i * 4
                    val a = ((pcm[b0].toInt() and 0xff) or (pcm[b0 + 1].toInt() shl 8)).toShort().toDouble()
                    val c = ((pcm[b0 + 2].toInt() and 0xff) or (pcm[b0 + 3].toInt() shl 8)).toShort().toDouble()
                    0.5 * (a + c)
                }
                sumSq += s24 * s24
                if (i > 0) {
                    val delta = s24 - prev24
                    diffSq += delta * delta
                }
                prev24 = s24
                acc8 += s24
                if ((i + 1) % 3 == 0 && idx8 < n8) {
                    d8[idx8++] = acc8 / 3.0
                    acc8 = 0.0
                }
            }
            val rms24 = sqrt(sumSq / n24)
            if (rms24 < 1.0) return false
            val diffRatio = sqrt(diffSq / (n24 - 1)) / rms24
            if (diffRatio < QUIET_MIN_DIFF_RATIO || diffRatio > QUIET_MAX_DIFF_RATIO) return false

            val m = n8 - 1
            if (m < MIN_PITCH_LAG_8K * 2) return false
            val pre = DoubleArray(m)
            val prefixSq = DoubleArray(m + 1)
            var sqAcc = 0.0
            for (i in 0 until m) {
                val v = d8[i + 1] - PRE_EMPHASIS * d8[i]
                pre[i] = v
                sqAcc += v * v
                prefixSq[i + 1] = sqAcc
            }
            val maxLag = minOf(MAX_PITCH_LAG_8K, m / 2)
            for (lag in MIN_PITCH_LAG_8K..maxLag) {
                val count = m - lag
                val e1 = prefixSq[count]
                val e2 = prefixSq[m] - prefixSq[lag]
                val denom = sqrt(e1 * e2)
                if (denom > 1e-6) {
                    var num = 0.0
                    for (i in 0 until count) {
                        num += pre[i] * pre[i + lag]
                    }
                    if (num / denom >= QUIET_MIN_VOICING) return true
                }
            }
            return false
        }
    }

    private var samples = 0

    fun update(
        rms: Int,
        samples24k: Int,
        autoGainScale: Double = 1.0,
        pcm: ByteArray? = null,
        sampleRateHz: Int = RealtimeVoiceCall.SAMPLE_RATE,
    ): Boolean {
        val active = rms >= thresholdFor(autoGainScale) ||
            (pcm != null && isQuietVoicedSpeech(pcm, sampleRateHz, rms, autoGainScale))
        samples = if (active) (samples + samples24k).coerceAtMost(1920) else 0
        return samples >= 1920 // 80 ms at 24 kHz
    }

    fun reset() {
        samples = 0
    }
}

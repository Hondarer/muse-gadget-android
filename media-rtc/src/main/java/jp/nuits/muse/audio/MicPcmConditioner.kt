package jp.nuits.muse.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.tanh

/**
 * Streaming microphone PCM16LE conditioner: an optional first-order high-pass filter (default 80 Hz,
 * matching the official firmware's DC and low-frequency rumble filter) followed by software gain in
 * dB and a C1-continuous soft-knee limiter above [SOFT_KNEE_AMPLITUDE] when amplifying.
 *
 * Filtering runs on the unscaled input before applying [gainDb], so changing [gainDb] live during
 * capture or wake-word tuning introduces no DC step click.
 */
class MicPcmConditioner(
    val sampleRateHz: Int,
    val highPassHz: Double = DEFAULT_HIGH_PASS_HZ,
    gainDb: Double = 0.0,
) {
    companion object {
        const val DEFAULT_HIGH_PASS_HZ = 80.0
        const val MIN_HIGH_PASS_HZ = 10.0
        const val MAX_HIGH_PASS_HZ = 400.0
        const val MIN_GAIN_DB = -24.0
        const val MAX_GAIN_DB = 30.0
        private const val SOFT_KNEE_AMPLITUDE = 26214.0 // ~80% full scale (-1.94 dBFS)
        private const val SOFT_HEADROOM = 32767.0 - SOFT_KNEE_AMPLITUDE

        private fun dbToScale(db: Double): Double {
            require(db.isFinite() && db in MIN_GAIN_DB..MAX_GAIN_DB) {
                "Mic gain must be between $MIN_GAIN_DB and $MAX_GAIN_DB dB"
            }
            return if (db == 0.0) 1.0 else 10.0.pow(db / 20.0)
        }
    }

    init {
        require(sampleRateHz > 0) { "Sample rate must be positive" }
        require(
            highPassHz.isFinite() && (
                highPassHz == 0.0 ||
                    (highPassHz in MIN_HIGH_PASS_HZ..MAX_HIGH_PASS_HZ && highPassHz < sampleRateHz / 2.0)
                )
        ) {
            "High-pass cutoff must be 0.0 (disabled) or in $MIN_HIGH_PASS_HZ..$MAX_HIGH_PASS_HZ Hz below Nyquist"
        }
    }

    private val hpfAlpha: Double = if (highPassHz == 0.0) {
        0.0
    } else {
        1.0 / (1.0 + 2.0 * PI * highPassHz / sampleRateHz.toDouble())
    }

    @Volatile
    private var currentGainDb: Double = 0.0

    @Volatile
    private var gainScale: Double = 1.0

    /** Software gain in dB ([MIN_GAIN_DB]..[MAX_GAIN_DB]). Can be updated while streaming. */
    var gainDb: Double
        get() = currentGainDb
        set(value) {
            val scale = dbToScale(value)
            currentGainDb = value
            gainScale = scale
        }

    private var initialized = false
    private var x1 = 0.0
    private var y1 = 0.0

    init {
        this.gainDb = gainDb
    }

    /** Clears the high-pass filter history while preserving [gainDb]. */
    @Synchronized
    fun reset() {
        initialized = false
        x1 = 0.0
        y1 = 0.0
    }

    /** Returns a conditioned copy of [pcmLe] (signed 16-bit little-endian mono PCM). */
    fun process(pcmLe: ByteArray): ByteArray {
        require(pcmLe.size % 2 == 0) { "Expected whole PCM16LE samples" }
        val copy = pcmLe.copyOf()
        processInPlace(copy, copy.size)
        return copy
    }

    @Synchronized
    internal fun processInPlace(pcmLe: ByteArray, length: Int = pcmLe.size) {
        require(length in 0..pcmLe.size && length % 2 == 0) { "Expected whole PCM16LE samples" }
        if (length == 0) return
        val scale = gainScale
        if (hpfAlpha == 0.0 && scale == 1.0) return

        val useHpf = hpfAlpha > 0.0
        val softLimit = scale > 1.0
        var prevX = x1
        var prevY = y1
        var init = initialized

        var idx = 0
        while (idx < length) {
            val lo = pcmLe[idx].toInt() and 0xff
            val hi = pcmLe[idx + 1].toInt() shl 8
            val sample = (lo or hi).toShort().toDouble()

            val filtered = if (!useHpf) {
                sample
            } else if (!init) {
                init = true
                prevX = sample
                prevY = 0.0
                0.0
            } else {
                val y = hpfAlpha * (prevY + sample - prevX)
                prevX = sample
                prevY = y
                y
            }

            val scaled = filtered * scale
            val outSample = if (softLimit && abs(scaled) > SOFT_KNEE_AMPLITUDE) {
                val excess = abs(scaled) - SOFT_KNEE_AMPLITUDE
                val limited = SOFT_KNEE_AMPLITUDE + SOFT_HEADROOM * tanh(excess / SOFT_HEADROOM)
                val signed = if (scaled < 0.0) -limited else limited
                round(signed).toInt().coerceIn(-32768, 32767)
            } else {
                round(scaled).toInt().coerceIn(-32768, 32767)
            }

            pcmLe[idx] = (outSample and 0xff).toByte()
            pcmLe[idx + 1] = ((outSample ushr 8) and 0xff).toByte()
            idx += 2
        }

        if (useHpf) {
            initialized = init
            x1 = prevX
            y1 = prevY
        }
    }
}

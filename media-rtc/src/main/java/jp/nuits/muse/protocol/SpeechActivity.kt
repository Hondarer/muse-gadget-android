package jp.nuits.muse.protocol

import kotlin.math.roundToInt

// Only controls call timeouts. Never discard quiet PCM based on this estimate.
internal class SpeechActivity {
    companion object {
        internal const val BASE_SPEECH_RMS = 120

        internal fun thresholdFor(autoGainScale: Double): Int {
            val scale = if (autoGainScale.isFinite() && autoGainScale > 1.0) autoGainScale else 1.0
            return (BASE_SPEECH_RMS * scale).roundToInt()
        }
    }

    private var samples = 0

    fun update(rms: Int, samples24k: Int, autoGainScale: Double = 1.0): Boolean {
        // Echo Show 5 unboosted: idle RMS around 20–60, quiet speech around 150–250.
        // Undo the frame's live automatic preamp scale completely so call silence timeouts remain
        // invariant to auto-gain and ambient noise rises below 120 unboosted RMS never extend calls.
        val threshold = thresholdFor(autoGainScale)
        samples = if (rms >= threshold) (samples + samples24k).coerceAtMost(1920) else 0
        return samples >= 1920 // 80 ms at 24 kHz
    }

    fun reset() {
        samples = 0
    }
}

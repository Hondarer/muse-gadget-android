package jp.nuits.muse.protocol

import kotlin.math.roundToInt

class MicStats {
    var sentSamples = 0L
        internal set
    var mutedSamples = 0L
        internal set
    var belowThresholdFrames = 0L
        internal set
    var gatedSamples = 0L
        internal set
    val sentSeconds get() = sentSamples / 24000.0
    val mutedSeconds get() = mutedSamples / 24000.0
    val gatedSeconds get() = gatedSamples / 24000.0
    val mutedFraction get() = if (sentSamples == 0L) 0.0 else mutedSamples.toDouble() / sentSamples
}

/** Count only frames accepted by the transport. The input position also includes discarded capture. */
internal class MicInput(
    private val threshold: Int,
    collectStats: Boolean,
    speechTimeoutSec: Double? = null,
    private var speechAfterBytes: Long = 0,
) {
    init {
        require(threshold in 0..32767) { "Mic threshold must be between 0 and 32767" }
        require(speechAfterBytes >= 0)
        speechTimeoutSec?.let { timeoutMs(it) }
    }

    val stats = if (collectStats) MicStats() else null
    private var lastSpeech: Long? = null
    private var quietBytes = speechTimeoutSec?.times(48000)
    private var quietSpeechSamples = 0
    @Volatile var noSpeech = false
        private set

    fun armWake(preRollBytes: Int) {
        require(preRollBytes in 0..48_000)
        if (quietBytes == null) {
            quietBytes = 5.0 * 48000
            speechAfterBytes = preRollBytes.toLong()
        }
    }

    data class Frame(
        val pcm: ByteArray,
        val rms: Int,
        val active: Boolean,
        val muted: Boolean,
        val capturedMs: Long,
        val autoGainScale: Double = 1.0,
        val wakeSpeechThreshold: Int = 300,
        val quietVoiced: Boolean = false,
        val samples24k: Int = pcm.size / 2,
    )

    fun prepare(
        pcm: ByteArray,
        eof: Boolean,
        now: Long,
        autoGainScale: Double = 1.0,
        sampleRateHz: Int = RealtimeVoiceCall.SAMPLE_RATE,
    ): Frame {
        val rms = RealtimeVoiceCall.pcmRms(pcm)
        val scale = SpeechActivity.normalizeScale(autoGainScale)
        val wakeThreshold = if (scale > 1.0) (300.0 * scale).roundToInt() else 300
        val samples24k = if (sampleRateHz == 48000) pcm.size / 4 else pcm.size / 2
        val quietVoiced = !eof && scale > 1.0 && (
            rms >= SpeechActivity.thresholdFor(scale) ||
                SpeechActivity.isQuietVoicedSpeech(pcm, sampleRateHz, rms, scale)
            )
        val quietConfirmed = quietVoiced && (quietSpeechSamples + samples24k >= 1920)
        val active = rms >= maxOf(wakeThreshold, threshold) || (quietConfirmed && rms >= threshold)
        val muted = eof || rms < threshold && lastSpeech?.let { now - it <= 400 } != true
        return Frame(
            pcm = if (muted && !eof) ByteArray(pcm.size) else pcm,
            rms = rms,
            active = active,
            muted = muted,
            capturedMs = now,
            autoGainScale = scale,
            wakeSpeechThreshold = wakeThreshold,
            quietVoiced = quietVoiced,
            samples24k = samples24k,
        )
    }

    fun gated(pcm: ByteArray, eof: Boolean = false) {
        quietSpeechSamples = 0
        if (!eof && stats != null) {
            stats.gatedSamples += pcm.size / 2
        }
    }

    fun sent(frame: Frame, eof: Boolean = false, position: Long = 0) {
        // A hold can discard prepared audio before the transport accepts it.
        if (frame.active) lastSpeech = frame.capturedMs
        quietSpeechSamples = if (!eof && !frame.muted && frame.quietVoiced) {
            (quietSpeechSamples + frame.samples24k).coerceAtMost(1920)
        } else {
            0
        }
        if (!eof && stats != null) {
            val samples = frame.pcm.size / 2
            stats.sentSamples += samples
            if (frame.rms < threshold) stats.belowThresholdFrames++
            if (frame.muted) stats.mutedSamples += samples
        }
        val left = quietBytes ?: return
        if (eof || position >= speechAfterBytes) {
            val speechHeard = !frame.muted && (
                frame.rms >= frame.wakeSpeechThreshold ||
                    (frame.autoGainScale > 1.0 && quietSpeechSamples >= 1920)
                )
            quietBytes = if (speechHeard) null else left - frame.pcm.size
            noSpeech = quietBytes?.let { it <= 0 } == true
        }
    }
}

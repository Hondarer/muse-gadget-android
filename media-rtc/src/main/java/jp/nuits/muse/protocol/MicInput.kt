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
    // Clearing the wake guard is final, so noise alone must never count here.
    private val quietSpeech = SpeechActivity(loudNoiseCounts = false)
    @Volatile var noSpeech = false
        private set

    fun armWake(preRollBytes: Int) {
        require(preRollBytes in 0..48_000)
        if (quietBytes == null) {
            quietBytes = 5.0 * 48000
            speechAfterBytes = preRollBytes.toLong()
        }
    }

    class Frame(
        val pcm: ByteArray,
        val rms: Int,
        val active: Boolean,
        val muted: Boolean,
        val capturedMs: Long,
        val wakeSpeechThreshold: Int,
        val evidence: SpeechEvidence,
        val quietSpeech: SpeechActivity.State?,
    )

    fun prepare(
        pcm: ByteArray,
        eof: Boolean,
        now: Long,
        autoGainScale: Double = 1.0,
        sampleRateHz: Int = RealtimeVoiceCall.SAMPLE_RATE,
    ): Frame {
        val rms = RealtimeVoiceCall.pcmRms(pcm)
        val scale = SpeechEvidence.normalizeScale(autoGainScale)
        val wakeThreshold = if (scale > 1.0) (300.0 * scale).roundToInt() else 300
        val samples24k = pcm.size / 2 / (sampleRateHz / RealtimeVoiceCall.SAMPLE_RATE)
        val evidence = SpeechEvidence.of(rms, samples24k, scale, if (eof) null else pcm, sampleRateHz)
        // Without automatic gain, keep the official 300 RMS rule alone.
        val quiet = if (!eof && scale > 1.0) quietSpeech.preview(evidence) else null
        val active = rms >= maxOf(wakeThreshold, threshold) || (quiet?.speech == true && rms >= threshold)
        val muted = eof || rms < threshold && lastSpeech?.let { now - it <= 400 } != true
        return Frame(
            pcm = if (muted && !eof) ByteArray(pcm.size) else pcm,
            rms = rms,
            active = active,
            muted = muted,
            capturedMs = now,
            wakeSpeechThreshold = wakeThreshold,
            evidence = evidence,
            quietSpeech = quiet,
        )
    }

    fun gated(pcm: ByteArray, eof: Boolean = false) {
        quietSpeech.reset()
        if (!eof && stats != null) {
            stats.gatedSamples += pcm.size / 2
        }
    }

    fun sent(frame: Frame, eof: Boolean = false, position: Long = 0) {
        // A hold can discard prepared audio before the transport accepts it.
        if (frame.active) lastSpeech = frame.capturedMs
        // The wake phrase before this boundary must not lend its last frames to the 80 ms.
        val counted = position >= speechAfterBytes
        val quiet = frame.quietSpeech.takeIf { !eof && !frame.muted && counted }
        if (quiet != null) quietSpeech.commit(quiet) else quietSpeech.reset()
        if (!eof && stats != null) {
            val samples = frame.pcm.size / 2
            stats.sentSamples += samples
            if (frame.rms < threshold) stats.belowThresholdFrames++
            if (frame.muted) stats.mutedSamples += samples
        }
        val left = quietBytes ?: return
        if (eof || counted) {
            val speechHeard = !frame.muted && (frame.rms >= frame.wakeSpeechThreshold || quiet?.speech == true)
            quietBytes = if (speechHeard) null else left - frame.pcm.size
            noSpeech = quietBytes?.let { it <= 0 } == true
        }
    }
}

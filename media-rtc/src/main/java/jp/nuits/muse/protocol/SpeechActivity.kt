package jp.nuits.muse.protocol

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** What one frame says about speech on its own. Levels are relative to the unboosted microphone. */
internal class SpeechEvidence private constructor(
    val samples: Int,
    val rawRms: Double,
    /** At or above the unboosted 120 RMS floor. */
    val loud: Boolean,
    /** Pre-emphasized autocorrelation at 8 kHz, which follows pitch and timbre but not level. */
    val shape: DoubleArray?,
    val voiced: Boolean,
    /** Neither half dominates, so the frame does not straddle the start or end of a sound. */
    val even: Boolean,
) {
    val candidate get() = loud || voiced

    companion object {
        internal const val BASE_SPEECH_RMS = 120
        private const val QUIET_BOOSTED_RMS = 320
        private const val QUIET_MIN_RAW_RMS = 55.0
        private const val QUIET_MIN_DIFF_RATIO = 0.145
        private const val QUIET_MAX_DIFF_RATIO = 0.85
        private const val MIN_VOICING = 0.58
        private const val PRE_EMPHASIS = 0.95
        private const val MIN_PITCH_LAG_8K = 6
        private const val MAX_PITCH_LAG_8K = 80
        private const val MAX_HALF_ENERGY_RATIO = 8.0

        internal fun normalizeScale(autoGainScale: Double): Double =
            if (autoGainScale.isFinite() && autoGainScale > 1.0) autoGainScale else 1.0

        internal fun thresholdFor(autoGainScale: Double): Int =
            (BASE_SPEECH_RMS * normalizeScale(autoGainScale)).roundToInt()

        /** Without [pcm], only the level is known. */
        fun of(
            rms: Int,
            samples24k: Int,
            autoGainScale: Double = 1.0,
            pcm: ByteArray? = null,
            sampleRateHz: Int = RealtimeVoiceCall.SAMPLE_RATE,
        ): SpeechEvidence {
            val scale = normalizeScale(autoGainScale)
            val raw = rms / scale
            val loud = rms >= thresholdFor(scale)
            val quiet = !loud && scale > 1.0 && rms >= QUIET_BOOSTED_RMS && raw >= QUIET_MIN_RAW_RMS
            val step = sampleRateHz / RealtimeVoiceCall.SAMPLE_RATE
            if (pcm == null || !loud && !quiet || pcm.size / 2 / step < 60) {
                return SpeechEvidence(samples24k, raw, loud, shape = null, voiced = false, even = false)
            }

            val n24 = pcm.size / 2 / step
            val s24 = DoubleArray(n24) { i ->
                var sum = 0
                for (k in 0 until step) {
                    val b = (i * step + k) * 2
                    sum += ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort()
                }
                sum.toDouble() / step
            }
            var firstHalf = 1e-6
            var secondHalf = 1e-6
            var differences = 0.0
            for (i in 0 until n24) {
                if (i < n24 / 2) firstHalf += s24[i] * s24[i] else secondHalf += s24[i] * s24[i]
                if (i > 0) differences += (s24[i] - s24[i - 1]) * (s24[i] - s24[i - 1])
            }
            val even = max(firstHalf / secondHalf, secondHalf / firstHalf) < MAX_HALF_ENERGY_RATIO
            // Below the floor, exclude low hum and broadband hiss before looking at periodicity.
            val differenceRatio = sqrt(differences / (firstHalf + secondHalf))
            if (quiet && differenceRatio !in QUIET_MIN_DIFF_RATIO..QUIET_MAX_DIFF_RATIO) {
                return SpeechEvidence(samples24k, raw, loud, shape = null, voiced = false, even = even)
            }

            val s8 = DoubleArray(n24 / 3) { i -> (s24[3 * i] + s24[3 * i + 1] + s24[3 * i + 2]) / 3 }
            val m = s8.size - 1
            val pre = DoubleArray(m) { i -> s8[i + 1] - PRE_EMPHASIS * s8[i] }
            val energy = DoubleArray(m + 1)
            for (i in 0 until m) energy[i + 1] = energy[i] + pre[i] * pre[i]
            val shape = DoubleArray(MAX_PITCH_LAG_8K)
            var voicing = 0.0
            for (lag in 1..min(MAX_PITCH_LAG_8K, m / 2)) {
                var product = 0.0
                for (i in 0 until m - lag) product += pre[i] * pre[i + lag]
                val head = energy[m - lag]
                val tail = energy[m] - energy[lag]
                val mean = sqrt(head * tail)
                if (lag >= MIN_PITCH_LAG_8K && mean > 1e-6) voicing = max(voicing, product / mean)
                // Dividing by the weaker side keeps a tone that starts mid-frame looking like itself.
                val weaker = min(head, tail)
                if (weaker > 1e-6) shape[lag - 1] = (product / weaker).coerceIn(-1.0, 1.0)
            }
            return SpeechEvidence(samples24k, raw, loud, shape, voiced = voicing >= MIN_VOICING, even = even)
        }
    }
}

/**
 * Only controls call timeouts. Never discard quiet PCM based on this estimate.
 *
 * Speech is 80 ms of evidence during which the level, pitch or timbre changes. A steady tone, buzz
 * or repeated beep has none, whatever its frequency. [loudNoiseCounts] also accepts 80 ms of
 * unvoiced sound at or above the 120 RMS floor: it keeps speech buried in room noise, at the cost
 * of accepting noise that loud. Leave it off where one false hit cannot be taken back.
 */
internal class SpeechActivity(private val loudNoiseCounts: Boolean = true) {
    private class Past(val evidence: SpeechEvidence, val end: Long, val run: Long)

    /** Immutable, so a caller can look at a frame and commit it only once it was really sent. */
    internal class State private constructor(
        private val history: List<Past>,
        private val clock: Long,
        private val run: Long,
        private val runSamples: Int,
        private val changedAt: Long?,
        private val noiseSamples: Int,
        val speech: Boolean,
    ) {
        constructor() : this(emptyList(), 0L, 0L, 0, null, 0, false)

        fun next(frame: SpeechEvidence, loudNoiseCounts: Boolean): State {
            val now = clock + frame.samples
            if (!frame.candidate) return State(history, now, run, 0, null, 0, false)
            val runId = if (runSamples == 0) run + 1 else run
            val samples = min(CONFIRM_SAMPLES, runSamples + frame.samples)
            var changed = changedAt
            var steady = false
            var kept = history
            if (frame.even) {
                val current = Past(frame, now, runId)
                kept = history.filter { now - it.end <= MEMORY_SAMPLES } + current
                val similar = if (frame.samples >= 960) SIMILAR_40MS else SIMILAR_20MS
                val level = recentLevel(kept, kept.lastIndex)
                for (i in kept.lastIndex - 1 downTo 0) {
                    val past = kept[i]
                    val back = now - past.end
                    if (past.run != runId) {
                        // A repeated beep sounds like the previous one; syllables do not.
                        if (differs(frame, past.evidence, similar)) changed = now
                        break
                    }
                    if (back in 960 until 1440) {
                        if (differs(frame, past.evidence, similar)) changed = now
                        if (alike(frame.shape, past.evidence.shape, similar)) steady = true
                    }
                    if (back in 960..4800 && level != null) {
                        val before = recentLevel(kept, i)
                        if (before != null && max(level / before, before / level) >= LEVEL_CHANGE) changed = now
                    }
                }
            }
            val noise = if (loudNoiseCounts && frame.loud && !frame.voiced && !steady) {
                min(CONFIRM_SAMPLES, noiseSamples + frame.samples)
            } else 0
            val speech = samples >= CONFIRM_SAMPLES && changed != null && now - changed <= CHANGE_VALID_SAMPLES ||
                noise >= CONFIRM_SAMPLES
            return State(kept, now, runId, samples, changed, noise, speech)
        }

        private companion object {
            const val CONFIRM_SAMPLES = 1920 // 80 ms at 24 kHz
            const val CHANGE_VALID_SAMPLES = 7680L // 320 ms
            const val MEMORY_SAMPLES = 24_000L // 1 s
            const val LEVEL_CHANGE = 2.0
            const val SIMILAR_40MS = 0.95
            const val SIMILAR_20MS = 0.90

            fun alike(a: DoubleArray?, b: DoubleArray?, similar: Double): Boolean =
                a != null && b != null && cosine(a, b) >= similar

            fun differs(a: SpeechEvidence, b: SpeechEvidence, similar: Double): Boolean =
                a.voiced && b.voiced && cosine(a.shape!!, b.shape!!) < similar

            fun cosine(a: DoubleArray, b: DoubleArray): Double {
                var ab = 0.0
                var aa = 0.0
                var bb = 0.0
                for (i in a.indices) {
                    ab += a[i] * b[i]
                    aa += a[i] * a[i]
                    bb += b[i] * b[i]
                }
                return ab / sqrt(aa * bb + 1e-9)
            }

            /** RMS of the 40 ms ending at [last] within one run, or null when it is shorter. */
            fun recentLevel(history: List<Past>, last: Int): Double? {
                var energy = 0.0
                var samples = 0
                var i = last
                while (i >= 0 && samples < 960 && history[i].run == history[last].run) {
                    val past = history[i--].evidence
                    energy += past.rawRms * past.rawRms * past.samples
                    samples += past.samples
                }
                return if (samples >= 960) sqrt(energy / samples) else null
            }
        }
    }

    private var state = State()

    fun preview(frame: SpeechEvidence): State = state.next(frame, loudNoiseCounts)

    fun commit(next: State) {
        state = next
    }

    fun update(frame: SpeechEvidence): Boolean {
        state = preview(frame)
        return state.speech
    }

    fun reset() {
        state = State()
    }
}

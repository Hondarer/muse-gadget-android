package jp.nuits.muse.protocol

import jp.nuits.muse.audio.MicPcmConditioner
import jp.nuits.muse.rtc.Pcm16To24
import jp.nuits.muse.rtc.Pcm24To48Upsampler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class SpeechActivityTest {
    private val rate = 16000
    private val frameSamples16k = 640 // 40 ms

    private fun noiseFrame16k(rms: Double, rng: java.util.Random, dc: Double = -500.0): ByteArray {
        val out = ByteArray(frameSamples16k * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until frameSamples16k) {
            val v = (dc + rms * rng.nextGaussian()).roundToInt().coerceIn(-32768, 32767)
            buf.put(i, v.toShort())
        }
        return out
    }

    private fun coloredNoiseFrames16k(
        frames: Int,
        rms: Double,
        brown: Boolean,
        seed: Long,
        dc: Double = -500.0,
    ): List<ByteArray> {
        val total = frames * frameSamples16k
        val raw = DoubleArray(total)
        val rng = java.util.Random(seed)
        if (brown) {
            var acc = 0.0
            for (i in 0 until total) {
                acc = 0.98 * acc + rng.nextGaussian()
                raw[i] = acc
            }
        } else {
            var b0 = 0.0; var b1 = 0.0; var b2 = 0.0; var b3 = 0.0; var b4 = 0.0; var b5 = 0.0; var b6 = 0.0
            for (i in 0 until total) {
                val w = rng.nextGaussian()
                b0 = 0.99886 * b0 + w * 0.0555179
                b1 = 0.99332 * b1 + w * 0.0750759
                b2 = 0.96900 * b2 + w * 0.1538520
                b3 = 0.86650 * b3 + w * 0.3104856
                b4 = 0.55000 * b4 + w * 0.5329522
                b5 = -0.7616 * b5 - w * 0.0168980
                raw[i] = b0 + b1 + b2 + b3 + b4 + b5 + b6 + w * 0.5362
                b6 = w * 0.115926
            }
        }
        val curRms = sqrt(raw.sumOf { it * it } / total)
        val scale = rms / curRms
        return List(frames) { f ->
            val out = ByteArray(frameSamples16k * 2)
            val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val base = f * frameSamples16k
            for (i in 0 until frameSamples16k) {
                val v = (dc + raw[base + i] * scale).roundToInt().coerceIn(-32768, 32767)
                buf.put(i, v.toShort())
            }
            out
        }
    }

    private fun frame(samples: (Int) -> Double, frameIndex: Int, dc: Double = -500.0): ByteArray {
        val out = ByteArray(frameSamples16k * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until frameSamples16k) {
            val v = dc + samples(frameIndex * frameSamples16k + i)
            buf.put(i, v.roundToInt().coerceIn(-32768, 32767).toShort())
        }
        return out
    }

    /**
     * Voiced syllables (280 ms of every 440 ms): pitch glides around 195 Hz and the formant moves
     * from vowel to vowel. Unit RMS over the voiced part, silence in between.
     */
    private fun speech(sample: Int): Double {
        val t = sample.toDouble() / rate
        val syllable = (t / 0.44).toInt()
        val at = t - syllable * 0.44
        if (at > 0.28) return 0.0
        val f0 = 195.0 + 25.0 * sin(2.0 * PI * 1.4 * t)
        val phase = 2.0 * PI * 195.0 * t - 25.0 / 1.4 * kotlin.math.cos(2.0 * PI * 1.4 * t)
        val formant = listOf(700.0, 350.0, 1100.0, 500.0)[syllable % 4] + 400.0 * at
        var sum = 0.0
        var power = 0.0
        for (h in 1..14) {
            val weight = 1.0 / (1.0 + ((h * f0 - formant) / 150.0).let { it * it }) + 0.05
            sum += weight * sin(h * phase)
            power += weight * weight / 2.0
        }
        return sin(PI * at / 0.28) * sqrt(2.0) * sum / sqrt(power)
    }

    private fun level(rms: Int, samples: Int = 960) = SpeechEvidence.of(rms, samples)

    private class Heard(val app: Long?, val video: Long?, val noSpeechAt: Long?)

    /** Runs captured frames through automatic gain, both call paths and the SDK wake guard. */
    private fun listen(autoGain: Boolean, frames: Int, raw: (Int) -> ByteArray): Heard {
        val conditioner = MicPcmConditioner(sampleRateHz = rate, autoGain = autoGain)
        val upsampler = Pcm16To24()
        val video = Pcm24To48Upsampler()
        val app = SpeechActivity()
        val videoApp = SpeechActivity()
        val mic = MicInput(threshold = 0, collectStats = false)
        mic.armWake(preRollBytes = 0)
        var appAt: Long? = null
        var videoAt: Long? = null
        var noSpeechAt: Long? = null
        var position = 0L
        for (f in 0 until frames) {
            val now = (f + 1) * 40L
            val pcm = upsampler.feed(conditioner.process(raw(f)))
            val scale = conditioner.lastFrameAutoGainScale
            val sent = mic.prepare(pcm, eof = false, now = now, autoGainScale = scale)
            if (app.update(sent.evidence) && appAt == null) appAt = now
            val pcm48 = video.feed(pcm)
            for (at in 0 until pcm48.size step 1920) {
                val part = pcm48.copyOfRange(at, at + 1920)
                val evidence = SpeechEvidence.of(RealtimeVoiceCall.pcmRms(part), 480, scale, part, 48000)
                if (videoApp.update(evidence) && videoAt == null) videoAt = now
            }
            mic.sent(sent, eof = false, position = position)
            position += pcm.size
            if (mic.noSpeech && noSpeechAt == null) noSpeechAt = now
        }
        return Heard(appAt, videoAt, noSpeechAt)
    }

    @Test fun quietSpeechCountsAfter80msInBothCallModes() {
        for (ms in listOf(20, 40)) {
            val activity = SpeechActivity()
            repeat(50) { assertFalse(activity.update(level(60, ms * 24))) }
            repeat(80 / ms - 1) { assertFalse(activity.update(level(154, ms * 24))) }
            assertTrue(activity.update(level(120, ms * 24)))
        }
    }

    @Test fun partialFramesCountActualSamples() {
        val activity = SpeechActivity()
        repeat(19) { assertFalse(activity.update(level(154, 100))) }
        assertTrue(activity.update(level(154, 20)))
    }

    @Test fun isolatedPeaksAndPlaybackDoNotBridgeSpeech() {
        val activity = SpeechActivity()
        assertFalse(activity.update(level(600)))
        assertFalse(activity.update(level(48)))
        assertFalse(activity.update(level(200)))
        activity.reset()
        assertFalse(activity.update(level(220)))
        assertTrue(activity.update(level(210)))
    }

    @Test fun thresholdFollowsTheAutomaticGain() {
        assertEquals(120, SpeechEvidence.thresholdFor(1.0))
        assertEquals(480, SpeechEvidence.thresholdFor(4.0))
        assertEquals(675, SpeechEvidence.thresholdFor(5.62341325))
    }

    @Test fun roomNoiseNeverClearsTheWakeGuardWithOrWithoutAutomaticGain() {
        for ((before, after) in listOf(12.0 to 12.0, 12.0 to 75.0, 24.0 to 60.0, 24.0 to 100.0, 70.0 to 150.0, 80.0 to 140.0)) {
            for (kind in listOf("white", "pink", "brown")) for (autoGain in listOf(false, true)) for (seed in 42L..45L) {
                val rng = java.util.Random(seed)
                val quiet = coloredNoiseFrames16k(25, before, brown = kind == "brown", seed = seed)
                val loud = coloredNoiseFrames16k(125, after, brown = kind == "brown", seed = seed + 100)
                val heard = listen(autoGain, 150) { f ->
                    if (kind == "white") noiseFrame16k(if (f < 25) before else after, rng)
                    else if (f < 25) quiet[f] else loud[f - 25]
                }
                val label = "$kind $before->$after autoGain=$autoGain seed=$seed"
                assertEquals(label, 5_000L, heard.noSpeechAt)
                // Below the unboosted 120 RMS floor the app's own silence timer must not restart either.
                if (after <= 75.0) assertNull(label, heard.app ?: heard.video)
            }
        }
    }

    @Test fun steadyTonesBuzzesAndBeepsAreNotSpeechAtAnyPitch() {
        val sounds = mutableMapOf<String, (Int) -> Double>()
        for (hz in listOf(300, 420, 600, 800, 1000, 1500, 3000, 4000)) {
            sounds["$hz Hz"] = { i -> sqrt(2.0) * sin(2.0 * PI * hz * i / rate) }
            sounds["$hz Hz beeps"] = { i ->
                if (i % 8000 < 3200) sqrt(2.0) * sin(2.0 * PI * hz * i / rate) else 0.0
            }
        }
        for (hz in listOf(100, 120)) sounds["$hz Hz buzz"] = { i ->
            (1..20).sumOf { sin(2.0 * PI * hz * it * i / rate) } / sqrt(10.0)
        }
        for ((name, sound) in sounds) for (after in listOf(75.0, 150.0)) for (autoGain in listOf(false, true)) {
            val rng = java.util.Random(42L)
            val heard = listen(autoGain, 150) { f ->
                frame({ i -> 12.0 * rng.nextGaussian() + if (f < 25) 0.0 else after * sound(i) }, f)
            }
            val label = "$name at $after RMS autoGain=$autoGain"
            assertNull(label, heard.app)
            assertNull(label, heard.video)
            assertEquals(label, 5_000L, heard.noSpeechAt)
        }
    }

    @Test fun quietSyllablesAreSpeechOnEveryPath() {
        for ((room, voice) in listOf(12.0 to 55.0, 12.0 to 78.0, 12.0 to 135.0, 24.0 to 78.0, 24.0 to 99.0, 24.0 to 155.0, 70.0 to 150.0, 80.0 to 140.0)) {
            val rng = java.util.Random(42L)
            val heard = listen(autoGain = true, frames = 150) { f ->
                frame({ i -> room * rng.nextGaussian() + if (f < 25) 0.0 else voice * speech(i - 25 * frameSamples16k) }, f)
            }
            val label = "$voice RMS over $room"
            assertTrue("$label app=${heard.app}", heard.app in 1_001L..2_500L)
            assertTrue("$label video=${heard.video}", heard.video in 1_001L..2_500L)
            assertNull("$label wake guard", heard.noSpeechAt)
        }
    }

    @Test fun thePreRollDoesNotLendItsLastFramesToTheWakeGuard() {
        val upsampler = Pcm16To24()
        val voiced = List(8) { f -> upsampler.feed(frame({ i -> 360.0 * speech(i + 640) }, f, dc = 0.0)) }
        val silence = ByteArray(1920)
        // 1 s of pre-roll, then [after] voiced frames, then silence.
        fun noSpeechAt(beforeBoundary: Int, after: Int): Long? {
            val mic = MicInput(threshold = 0, collectStats = false)
            mic.armWake(preRollBytes = 48_000)
            for (f in 0 until 160) {
                val pcm = if (f in 25 - beforeBoundary until 25 + after) voiced[f - 25 + beforeBoundary] else silence
                mic.sent(mic.prepare(pcm, eof = false, now = f * 40L, autoGainScale = 2.0), eof = false, position = f * 1920L)
                if (mic.noSpeech) return (f - 24) * 40L
            }
            return null
        }
        assertEquals(5_000L, noSpeechAt(beforeBoundary = 0, after = 1))
        assertEquals(5_000L, noSpeechAt(beforeBoundary = 1, after = 1))
        assertEquals(5_000L, noSpeechAt(beforeBoundary = 5, after = 1))
        assertNull(noSpeechAt(beforeBoundary = 0, after = 6))
    }
}

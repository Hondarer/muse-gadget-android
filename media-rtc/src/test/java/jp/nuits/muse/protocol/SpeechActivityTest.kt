package jp.nuits.muse.protocol

import jp.nuits.muse.audio.MicPcmConditioner
import jp.nuits.muse.rtc.Pcm16To24
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun sineFrame16k(frameIndex: Int, rms: Double, hz: Double = 420.0, dc: Double = -500.0): ByteArray {
        val amp = rms * sqrt(2.0)
        val out = ByteArray(frameSamples16k * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val base = frameIndex * frameSamples16k
        for (i in 0 until frameSamples16k) {
            val v = (dc + amp * sin(2.0 * PI * hz * (base + i) / rate)).roundToInt().coerceIn(-32768, 32767)
            buf.put(i, v.toShort())
        }
        return out
    }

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

    @Test fun quietSpeechCountsAfter80msInBothCallModes() {
        for (ms in listOf(20L, 40L)) {
            val activity = SpeechActivity()
            repeat(50) { assertFalse(activity.update(60, ms.toInt() * 24)) }
            repeat((80 / ms).toInt() - 1) { assertFalse(activity.update(154, ms.toInt() * 24)) }
            assertTrue(activity.update(120, ms.toInt() * 24))
        }
    }

    @Test fun partialFramesCountActualSamples() {
        val activity = SpeechActivity()
        repeat(19) { assertFalse(activity.update(154, 100)) }
        assertTrue(activity.update(154, 20))
    }

    @Test fun isolatedPeaksAndPlaybackDoNotBridgeSpeech() {
        val activity = SpeechActivity()
        assertFalse(activity.update(600, 960))
        assertFalse(activity.update(48, 960))
        assertFalse(activity.update(200, 960))
        activity.reset()
        assertFalse(activity.update(220, 960))
        assertTrue(activity.update(210, 960))
    }

    @Test fun autoGainScalingSeparatesAmbientRisesFromSpeechTimeoutWhileDetectingQuietSpeech() {
        // 1. All 6 ambient rise scenarios (plus pink and brown HVAC/fan noise) must produce
        // zero false speech and exact 5,000 ms expiry with both autoGain=false and autoGain=true.
        val ambientScenarios = listOf(
            Triple("sine 23->59", 23.0 to 59.0, "sine"),
            Triple("sine 23->93", 23.0 to 93.0, "sine"),
            Triple("sine 12->70", 12.0 to 70.0, "sine"),
            Triple("noise 24->60", 24.0 to 60.0, "white"),
            Triple("noise 24->100", 24.0 to 100.0, "white"),
            Triple("noise 12->75", 12.0 to 75.0, "white"),
            Triple("pink 12->75", 12.0 to 75.0, "pink"),
            Triple("pink 24->100", 24.0 to 100.0, "pink"),
            Triple("brown 12->75", 12.0 to 75.0, "brown"),
            Triple("brown 24->100", 24.0 to 100.0, "brown"),
        )
        for ((label, levels, kind) in ambientScenarios) {
            val preColored = when (kind) {
                "pink" -> coloredNoiseFrames16k(25, levels.first, brown = false, seed = 42L)
                "brown" -> coloredNoiseFrames16k(25, levels.first, brown = true, seed = 42L)
                else -> emptyList()
            }
            val postColored = when (kind) {
                "pink" -> coloredNoiseFrames16k(175, levels.second, brown = false, seed = 43L)
                "brown" -> coloredNoiseFrames16k(175, levels.second, brown = true, seed = 43L)
                else -> emptyList()
            }
            for (autoGain in listOf(false, true)) {
                val conditioner = MicPcmConditioner(sampleRateHz = rate, autoGain = autoGain)
                val upsampler = Pcm16To24()
                val activity = SpeechActivity()
                val timer = CallSilenceTimer(CallSilenceConfig(initialTimeoutMs = 5_000L)) {}
                timer.expired(busy = false, nowMs = 0L)
                val rng = java.util.Random(42L)
                var speechFrames = 0
                var expiredAtMs = -1L
                for (f in 0 until 200) {
                    val raw = when (kind) {
                        "white" -> noiseFrame16k(if (f < 25) levels.first else levels.second, rng)
                        "pink", "brown" -> if (f < 25) preColored[f] else postColored[f - 25]
                        else -> sineFrame16k(f, if (f < 25) levels.first else levels.second)
                    }
                    val pcm24k = upsampler.feed(conditioner.process(raw))
                    val rms = RealtimeVoiceCall.pcmRms(pcm24k)
                    if (activity.update(rms, pcm24k.size / 2, conditioner.lastFrameAutoGainScale, pcm24k)) {
                        speechFrames++
                        timer.speech()
                    }
                    val nowMs = (f + 1) * 40L
                    if (expiredAtMs < 0L && timer.expired(busy = false, nowMs = nowMs)) {
                        expiredAtMs = nowMs
                    }
                }
                assertEquals("$label autoGain=$autoGain must not false-trigger speech", 0, speechFrames)
                assertEquals("$label autoGain=$autoGain must expire at 5000 ms", 5_000L, expiredAtMs)
            }
        }

        // 2. Quiet and whisper far-field speech (restoring 78 & 99 RMS alongside 135 & 155 RMS)
        // must trigger within 80 ms across Echo Show 5 idle (~24 RMS) and ultra-quiet (~12 RMS) rooms.
        assertEquals(120, SpeechActivity.thresholdFor(1.0))
        assertEquals(480, SpeechActivity.thresholdFor(4.0))
        assertEquals(675, SpeechActivity.thresholdFor(5.62341325))
        val speechProfiles = listOf(
            24.0 to 155.0, // Echo Show 5 idle (~24 RMS) -> quiet speech (~155 RMS)
            24.0 to 135.0, // Echo Show 5 idle (~24 RMS) -> softer quiet speech (~135 RMS)
            24.0 to 99.0,  // Echo Show 5 idle (~24 RMS) -> soft whisper (~99 RMS, aided by autoGain)
            12.0 to 135.0, // Ultra-quiet mic (~12 RMS, +15 dB autoGain) -> quiet speech (~135 RMS)
            12.0 to 78.0,  // Ultra-quiet mic (~12 RMS, +15 dB autoGain) -> whisper (~78 RMS)
        )
        for ((idleRms, speechRms) in speechProfiles) {
            val conditioner = MicPcmConditioner(sampleRateHz = rate, autoGain = true)
            val upsampler = Pcm16To24()
            val activity = SpeechActivity()
            for (f in 0 until 25) {
                val pcm24k = upsampler.feed(conditioner.process(sineFrame16k(f, idleRms)))
                assertFalse(
                    activity.update(
                        RealtimeVoiceCall.pcmRms(pcm24k),
                        pcm24k.size / 2,
                        conditioner.lastFrameAutoGainScale,
                        pcm24k,
                    ),
                )
            }
            val speech1 = upsampler.feed(conditioner.process(sineFrame16k(25, speechRms, hz = 1000.0)))
            assertFalse(
                activity.update(
                    RealtimeVoiceCall.pcmRms(speech1),
                    speech1.size / 2,
                    conditioner.lastFrameAutoGainScale,
                    speech1,
                ),
            )
            val speech2 = upsampler.feed(conditioner.process(sineFrame16k(26, speechRms, hz = 1000.0)))
            assertTrue(
                "profile idle=$idleRms speech=$speechRms must trigger at 80 ms",
                activity.update(
                    RealtimeVoiceCall.pcmRms(speech2),
                    speech2.size / 2,
                    conditioner.lastFrameAutoGainScale,
                    speech2,
                ),
            )
        }
    }

    @Test fun quietSyllableModulatedVoicedSpeechAvoidsFiveSecondSilenceExpiry() {
        // Synthetic voiced speech: harmonic glottal train (F0=195 Hz, formant emphasis 780/1560 Hz)
        // with realistic syllable bursts (280 ms voiced / 440 ms pause) over 12 RMS background noise.
        val totalFrames = 125 // 5.0 s
        val totalSamples = totalFrames * frameSamples16k
        val voiceWave = DoubleArray(totalSamples)
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / rate
            val cyclePos = (t % 0.72)
            val env = if (cyclePos in 0.16..0.44) sin(PI * (cyclePos - 0.16) / 0.28) else 0.0
            val f0 = 195.0 + 18.0 * sin(2.0 * PI * 1.4 * t)
            val harmonics = 0.25 * sin(2.0 * PI * f0 * t) +
                0.55 * sin(2.0 * PI * 4.0 * f0 * t) +
                0.45 * sin(2.0 * PI * 6.0 * f0 * t) +
                0.30 * sin(2.0 * PI * 8.0 * f0 * t)
            voiceWave[i] = env * harmonics
        }
        val baseRms = sqrt(voiceWave.sumOf { it * it } / totalSamples)

        for (overallRms in listOf(35.0, 45.0, 55.0, 75.0, 95.0)) {
            val scale = overallRms / baseRms
            val rng = java.util.Random(42L)
            val conditioner = MicPcmConditioner(sampleRateHz = rate, autoGain = true)
            val upsampler = Pcm16To24()
            val activity = SpeechActivity()
            val timer = CallSilenceTimer(CallSilenceConfig(initialTimeoutMs = 5_000L)) {}
            timer.expired(busy = false, nowMs = 0L)
            var firstHitMs = -1L
            var expired = false
            for (f in 0 until totalFrames) {
                val raw = ByteArray(frameSamples16k * 2)
                val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val base = f * frameSamples16k
                for (i in 0 until frameSamples16k) {
                    val s = -500.0 + 12.0 * rng.nextGaussian() + voiceWave[base + i] * scale
                    buf.put(i, s.roundToInt().coerceIn(-32768, 32767).toShort())
                }
                val pcm24k = upsampler.feed(conditioner.process(raw))
                val rms = RealtimeVoiceCall.pcmRms(pcm24k)
                val nowMs = (f + 1) * 40L
                if (activity.update(rms, pcm24k.size / 2, conditioner.lastFrameAutoGainScale, pcm24k)) {
                    if (firstHitMs < 0L) firstHitMs = nowMs
                    timer.speech()
                }
                if (timer.expired(busy = false, nowMs = nowMs)) {
                    expired = true
                }
            }
            assertTrue("overallRms=$overallRms must be detected before 5s (firstHit=$firstHitMs)", firstHitMs in 1L..2_500L)
            assertFalse("overallRms=$overallRms must not expire 5s silence timer", expired)
        }
    }

    @Test fun standardWakeMicInputPreservesFiveSecondNoSpeechAcrossAutoGainAmbientRises() {
        val scenarios = listOf(
            Triple("noise 12->75", 12.0 to 75.0, true),
            Triple("noise 24->100", 24.0 to 100.0, true),
            Triple("noise 24->60", 24.0 to 60.0, true),
            Triple("noise 12->12", 12.0 to 12.0, true),
            Triple("sine 23->93", 23.0 to 93.0, false),
        )
        for ((label, levels, isNoise) in scenarios) {
            for (autoGain in listOf(false, true)) {
                val conditioner = MicPcmConditioner(sampleRateHz = rate, autoGain = autoGain)
                val upsampler = Pcm16To24()
                val mic = MicInput(threshold = 0, collectStats = false)
                mic.armWake(preRollBytes = 0)
                val rng = java.util.Random(42L)
                var pos = 0L
                var noSpeechAtMs = -1L
                for (f in 0 until 150) {
                    val target = if (f < 25) levels.first else levels.second
                    val raw = if (isNoise) noiseFrame16k(target, rng) else sineFrame16k(f, target)
                    val pcm24k = upsampler.feed(conditioner.process(raw))
                    val frame = mic.prepare(pcm24k, eof = false, now = f * 40L, autoGainScale = conditioner.lastFrameAutoGainScale)
                    mic.sent(frame, eof = false, position = pos)
                    pos += pcm24k.size
                    if (noSpeechAtMs < 0L && mic.noSpeech) {
                        noSpeechAtMs = (f + 1) * 40L
                    }
                }
                assertEquals("$label autoGain=$autoGain must trigger no_speech at 5000 ms", 5_000L, noSpeechAtMs)
            }
        }

        // Quiet far-field speech under autoGain clears the wake no_speech guard within 80 ms.
        val conditioner = MicPcmConditioner(sampleRateHz = rate, autoGain = true)
        val upsampler = Pcm16To24()
        val mic = MicInput(threshold = 0, collectStats = false)
        mic.armWake(preRollBytes = 0)
        var pos = 0L
        for (f in 0 until 150) {
            val raw = if (f in 25..28) sineFrame16k(f, 78.0, hz = 1000.0) else sineFrame16k(f, 12.0)
            val pcm24k = upsampler.feed(conditioner.process(raw))
            val frame = mic.prepare(pcm24k, eof = false, now = f * 40L, autoGainScale = conditioner.lastFrameAutoGainScale)
            mic.sent(frame, eof = false, position = pos)
            pos += pcm24k.size
        }
        assertFalse("quiet speech under autoGain must clear no_speech", mic.noSpeech)
    }
}

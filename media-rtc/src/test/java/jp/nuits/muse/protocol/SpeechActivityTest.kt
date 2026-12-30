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

class SpeechActivityTest {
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
        val rate = 16000
        val frameSamples16k = 640 // 40 ms

        fun sineFrame16k(frameIndex: Int, rms: Double, hz: Double = 420.0, dc: Double = -500.0): ByteArray {
            val amp = rms * kotlin.math.sqrt(2.0)
            val out = ByteArray(frameSamples16k * 2)
            val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val base = frameIndex * frameSamples16k
            for (i in 0 until frameSamples16k) {
                val v = (dc + amp * sin(2.0 * PI * hz * (base + i) / rate)).roundToInt().coerceIn(-32768, 32767)
                buf.put(i, v.toShort())
            }
            return out
        }

        fun noiseFrame16k(rms: Double, rng: java.util.Random, dc: Double = -500.0): ByteArray {
            val out = ByteArray(frameSamples16k * 2)
            val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (i in 0 until frameSamples16k) {
                val v = (dc + rms * rng.nextGaussian()).roundToInt().coerceIn(-32768, 32767)
                buf.put(i, v.toShort())
            }
            return out
        }

        // 1. Wide range of non-speech ambient rises (all below 120 raw RMS, including +15 dB max auto-gain
        // quiet floors jumping to 70-100 RMS) must match autoGain=false: zero false speech and exact 5,000 ms expiry.
        val ambientScenarios = listOf(
            Triple("sine 23->59", 23.0 to 59.0, false),
            Triple("sine 23->93", 23.0 to 93.0, false),
            Triple("sine 12->70", 12.0 to 70.0, false),
            Triple("noise 24->60", 24.0 to 60.0, true),
            Triple("noise 24->100", 24.0 to 100.0, true),
            Triple("noise 12->75", 12.0 to 75.0, true),
        )
        for ((label, levels, isNoise) in ambientScenarios) {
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
                    val targetRms = if (f < 25) levels.first else levels.second
                    val raw = if (isNoise) noiseFrame16k(targetRms, rng) else sineFrame16k(f, targetRms)
                    val pcm24k = upsampler.feed(conditioner.process(raw))
                    val rms = RealtimeVoiceCall.pcmRms(pcm24k)
                    if (activity.update(rms, pcm24k.size / 2, conditioner.lastFrameAutoGainScale)) {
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

        // 2. Quiet speech above the unboosted 120 RMS speech threshold triggers within 80 ms
        // across both Echo Show 5 idle (~24 RMS) and ultra-quiet max-boost (+15 dB, ~12 RMS) rooms.
        assertEquals(120, SpeechActivity.thresholdFor(1.0))
        assertEquals(480, SpeechActivity.thresholdFor(4.0))
        assertEquals(675, SpeechActivity.thresholdFor(5.62341325))
        val speechProfiles = listOf(
            24.0 to 155.0, // Echo Show 5 idle (~24 RMS) -> quiet speech (~155 RMS)
            24.0 to 135.0, // Echo Show 5 idle (~24 RMS) -> softer quiet speech (~135 RMS)
            12.0 to 135.0, // Ultra-quiet mic (~12 RMS, +15 dB autoGain) -> quiet speech (~135 RMS)
        )
        for ((idleRms, speechRms) in speechProfiles) {
            val conditioner = MicPcmConditioner(sampleRateHz = rate, autoGain = true)
            val upsampler = Pcm16To24()
            val activity = SpeechActivity()
            for (f in 0 until 25) {
                val pcm24k = upsampler.feed(conditioner.process(sineFrame16k(f, idleRms)))
                assertFalse(
                    activity.update(RealtimeVoiceCall.pcmRms(pcm24k), pcm24k.size / 2, conditioner.lastFrameAutoGainScale),
                )
            }
            val speech1 = upsampler.feed(conditioner.process(sineFrame16k(25, speechRms, hz = 1000.0)))
            assertFalse(
                activity.update(RealtimeVoiceCall.pcmRms(speech1), speech1.size / 2, conditioner.lastFrameAutoGainScale),
            )
            val speech2 = upsampler.feed(conditioner.process(sineFrame16k(26, speechRms, hz = 1000.0)))
            assertTrue(
                "profile idle=$idleRms speech=$speechRms must trigger at 80 ms",
                activity.update(RealtimeVoiceCall.pcmRms(speech2), speech2.size / 2, conditioner.lastFrameAutoGainScale),
            )
        }
    }
}

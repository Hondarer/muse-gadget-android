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

    @Test fun autoGainScalingSuppressesAmbientRiseWhileDetectingQuietAndWhisperSpeech() {
        val rate = 16000
        val frameSamples16k = 640 // 40 ms

        fun frame16k(frameIndex: Int, amp: Double, hz: Double = 420.0, dc: Double = -500.0): ByteArray {
            val out = ByteArray(frameSamples16k * 2)
            val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val base = frameIndex * frameSamples16k
            for (i in 0 until frameSamples16k) {
                val v = (dc + amp * sin(2.0 * PI * hz * (base + i) / rate)).roundToInt().coerceIn(-32768, 32767)
                buf.put(i, v.toShort())
            }
            return out
        }

        // 1. Ambient noise increase (raw ~23 RMS -> ~59 RMS, zero speech) with auto-gain enabled:
        // must produce zero false speech detections and hang up at the exact 5,000 ms initial wake limit.
        for (autoGain in listOf(false, true)) {
            val conditioner = MicPcmConditioner(sampleRateHz = rate, autoGain = autoGain)
            val upsampler = Pcm16To24()
            val activity = SpeechActivity()
            val timer = CallSilenceTimer(CallSilenceConfig(initialTimeoutMs = 5_000L)) {}
            timer.expired(busy = false, nowMs = 0L)
            var speechFrames = 0
            var expiredAtMs = -1L
            for (f in 0 until 200) {
                val amp = if (f < 25) 34.0 else 86.0
                val pcm24k = upsampler.feed(conditioner.process(frame16k(f, amp)))
                val rms = RealtimeVoiceCall.pcmRms(pcm24k)
                if (activity.update(rms, pcm24k.size / 2, conditioner.autoGainScale)) {
                    speechFrames++
                    timer.speech()
                }
                val nowMs = (f + 1) * 40L
                if (expiredAtMs < 0L && timer.expired(busy = false, nowMs = nowMs)) {
                    expiredAtMs = nowMs
                }
            }
            assertEquals("autoGain=$autoGain must not false-trigger speech on ambient rise", 0, speechFrames)
            assertEquals("autoGain=$autoGain must expire at 5000 ms", 5_000L, expiredAtMs)
        }

        // 2. Quiet and soft far-field speech above idle noise must trigger within 80 ms (2 x 40 ms frames).
        val profiles = listOf(
            34.0 to 220.0, // Echo Show 5 idle (~24 RMS) -> quiet speech (~155 RMS)
            34.0 to 140.0, // Echo Show 5 idle (~24 RMS) -> soft whisper (~99 RMS, aided by autoGain)
            17.0 to 110.0, // Ultra-quiet mic (~12 RMS) -> quiet speech (~78 RMS, +15 dB autoGain)
        )
        for ((idleAmp, speechAmp) in profiles) {
            val conditioner = MicPcmConditioner(sampleRateHz = rate, autoGain = true)
            val upsampler = Pcm16To24()
            val activity = SpeechActivity()
            for (f in 0 until 25) {
                val pcm24k = upsampler.feed(conditioner.process(frame16k(f, idleAmp)))
                assertFalse(activity.update(RealtimeVoiceCall.pcmRms(pcm24k), pcm24k.size / 2, conditioner.autoGainScale))
            }
            val speech1 = upsampler.feed(conditioner.process(frame16k(25, speechAmp, hz = 1000.0)))
            assertFalse(activity.update(RealtimeVoiceCall.pcmRms(speech1), speech1.size / 2, conditioner.autoGainScale))
            val speech2 = upsampler.feed(conditioner.process(frame16k(26, speechAmp, hz = 1000.0)))
            assertTrue(
                "profile idle=$idleAmp speech=$speechAmp must trigger at 80 ms",
                activity.update(RealtimeVoiceCall.pcmRms(speech2), speech2.size / 2, conditioner.autoGainScale),
            )
        }
    }
}

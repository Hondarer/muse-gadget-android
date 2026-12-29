package jp.nuits.muse.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class MicPcmConditionerTest {
    private fun encode(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
        return out
    }

    private fun decode(pcmLe: ByteArray): ShortArray {
        val out = ShortArray(pcmLe.size / 2)
        ByteBuffer.wrap(pcmLe).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    private fun sineWithDc(rate: Int, count: Int, hz: Double, amp: Double, dc: Double = 0.0): ByteArray =
        encode(ShortArray(count) { i ->
            (dc + amp * sin(2.0 * PI * hz * i / rate)).roundToInt().coerceIn(-32768, 32767).toShort()
        })

    private fun steadyAmplitude(samples: ShortArray, rate: Int, hz: Double, skip: Int = 800): Double {
        var c = 0.0
        var s = 0.0
        val n = (samples.size - skip).toDouble()
        for (i in skip until samples.size) {
            val v = samples[i].toDouble()
            c += v * cos(2.0 * PI * hz * i / rate)
            s += v * sin(2.0 * PI * hz * i / rate)
        }
        c *= 2.0 / n
        s *= 2.0 / n
        return sqrt(c * c + s * s)
    }

    @Test fun bypassWhenHighPassDisabledAndUnityGainDoesNotMutateInput() {
        val raw = sineWithDc(rate = 16000, count = 640, hz = 1000.0, amp = 4000.0, dc = -750.0)
        val snapshot = raw.copyOf()
        val conditioner = MicPcmConditioner(sampleRateHz = 16000, highPassHz = 0.0, gainDb = 0.0)
        val out = conditioner.process(raw)
        assertArrayEquals(snapshot, raw)
        assertArrayEquals(snapshot, out)
    }

    @Test fun removesDcOffsetWithoutStartupSpikeAndAmplifiesQuietSpeechBand() {
        val rate = 16000
        // Quiet speech (amplitude 250 ~ -42 dBFS) riding on a -1500 DC offset, boosted by +18 dB (~7.94x).
        val input = sineWithDc(rate = rate, count = 4800, hz = 1000.0, amp = 250.0, dc = -1500.0)
        val conditioner = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, gainDb = 18.0)
        val out = decode(conditioner.process(input))

        // First sample must not produce an amplified -1500 * 7.94 = -11915 DC step click;
        // sample 1 reflects only the amplified 1 kHz sine slope (250 * sin(pi/8) * 0.97 * 7.94 ~ 739).
        assertEquals(0, out[0].toInt())
        assertEquals(739.0, out[1].toDouble(), 25.0)

        val steadyMean = (1600 until out.size).sumOf { out[it].toDouble() } / (out.size - 1600)
        assertTrue("steady DC mean should vanish, got $steadyMean", abs(steadyMean) < 5.0)

        val amp1k = steadyAmplitude(out, rate, 1000.0)
        assertEquals(250.0 * 7.943282, amp1k, 40.0)

        // Low-frequency rumble (20 Hz) is attenuated strongly relative to 1 kHz.
        val rumble = decode(
            MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, gainDb = 0.0)
                .process(sineWithDc(rate = rate, count = 4800, hz = 20.0, amp = 4000.0))
        )
        assertTrue("20 Hz rumble should drop below 30%, got ${steadyAmplitude(rumble, rate, 20.0)}",
            steadyAmplitude(rumble, rate, 20.0) < 1100.0)
    }

    @Test fun chunkBoundariesMatchWholeStreamAndLiveGainChangesStayClickFree() {
        val input = sineWithDc(rate = 24000, count = 2400, hz = 650.0, amp = 500.0, dc = 900.0)
        val whole = MicPcmConditioner(sampleRateHz = 24000, highPassHz = 80.0, gainDb = 12.0).process(input)

        val chunked = MicPcmConditioner(sampleRateHz = 24000, highPassHz = 80.0, gainDb = 12.0)
        var offset = 0
        var acc = ByteArray(0)
        for (step in listOf(2, 6, 34, 960, 1920, input.size)) {
            if (offset >= input.size) break
            val end = minOf(input.size, offset + step)
            acc += chunked.process(input.copyOfRange(offset, end))
            offset = end
        }
        if (offset < input.size) acc += chunked.process(input.copyOfRange(offset, input.size))
        assertArrayEquals(whole, acc)

        // Changing gain live on a constant DC input must not inject a step transient.
        val dcOnly = encode(ShortArray(640) { 2000 })
        val dynamic = MicPcmConditioner(sampleRateHz = 16000, highPassHz = 80.0, gainDb = 6.0)
        dynamic.process(dcOnly)
        dynamic.gainDb = 24.0
        val afterStep = decode(dynamic.process(dcOnly))
        assertTrue(afterStep.all { abs(it.toInt()) <= 1 })
        dynamic.reset()
        assertEquals(24.0, dynamic.gainDb, 0.0)
    }

    @Test fun softLimiterBoundsPeaksSmoothlyAndRejectsInvalidArguments() {
        val rate = 16000
        // Loud close-talk speech (amplitude 12000) under +15 dB gain (~5.62x -> 67480 linear peak).
        val loud = sineWithDc(rate = rate, count = 3200, hz = 500.0, amp = 12000.0)
        val cond = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, gainDb = 15.0)
        val soft = decode(cond.process(loud))
        val maxAbs = soft.maxOf { abs(it.toInt()) }
        assertTrue("peak bounded within int16: $maxAbs", maxAbs in 30000..32767)

        // Compare 5th harmonic (2500 Hz) against hard clipping at +/-32767: soft limiting reduces splatter.
        val hard = ShortArray(soft.size) { i ->
            (12000.0 * 5.623413 * sin(2.0 * PI * 500.0 * i / rate)).roundToInt().coerceIn(-32768, 32767).toShort()
        }
        val h5Soft = steadyAmplitude(soft, rate, 2500.0)
        val h5Hard = steadyAmplitude(hard, rate, 2500.0)
        assertTrue("soft limiter 5th harmonic ($h5Soft) < hard clip ($h5Hard)", h5Soft < h5Hard)

        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(0) }
        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(16000, highPassHz = -1.0) }
        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(16000, highPassHz = 500.0) }
        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(16000, gainDb = 40.0) }
        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(16000, gainDb = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { cond.process(byteArrayOf(0)) }
    }
}

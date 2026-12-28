package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OverallLimitTest {
    private val graceMs = graceTimeoutMs(DEFAULT_OVERALL_GRACE_SEC)

    @Test fun beforeTheLimitNever() {
        assertFalse(overallDue(299_999, 300_000, busy = false, graceMs = graceMs))
        assertFalse(overallDue(299_999, 300_000, busy = true, graceMs = 0L))
    }

    @Test fun zeroGraceEndsAtTheLimitEvenWhenBusy() {
        assertTrue(overallDue(300_000, 300_000, busy = true))
        assertTrue(overallDue(300_000, 300_000, busy = false))
    }

    @Test fun atTheLimitWhenQuietEndsImmediately() {
        assertTrue(overallDue(300_000, 300_000, busy = false, graceMs = graceMs))
    }

    @Test fun waitsWhileMuseSpeaksUpToGraceCeiling() {
        assertFalse(overallDue(300_000, 300_000, busy = true, graceMs = graceMs))
        assertFalse(overallDue(300_000 + graceMs - 1, 300_000, busy = true, graceMs = graceMs))
        assertTrue(overallDue(300_000 + graceMs, 300_000, busy = true, graceMs = graceMs))
    }

    @Test fun graceTimeoutValidatesNonNegativeFiniteSeconds() {
        assertEquals(0L, graceTimeoutMs(0.0))
        assertEquals(120_000L, graceTimeoutMs(120.0))
        assertThrows(IllegalArgumentException::class.java) { graceTimeoutMs(-1.0) }
        assertThrows(IllegalArgumentException::class.java) { graceTimeoutMs(Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { graceTimeoutMs(Double.POSITIVE_INFINITY) }
    }

    @Test fun retiredToolTurnDoesNotHoldGraceOrSilenceBusyAfterPlaybackEnds() {
        val turns = VoiceTurns {}
        val sink = object : VoicePcmSink {
            override val queueCapacityBytes = 0
            override val queuedBytes = 0
            override fun writePcm(pcm: ByteArray): Int = 0
            override fun flushPcm(): Int = 0
        }
        val playback = VoicePlayback(sink, halfDuplex = true, emit = {})

        turns.turn(JSONObject().put("type", "hatch.voice.turn_started")
            .put("submission_message_id", "sub1").put("item_id", "item1"))
        assertTrue(isVoiceReplyBusy(turns, playback))

        val created = JSONObject().put("type", "response.created")
            .put("response", JSONObject().put("id", "r1"))
        turns.response("response.created", created.optJSONObject("response"))
        playback.event(created)
        assertTrue(isVoiceReplyBusy(turns, playback))

        val done = JSONObject().put("type", "response.done")
            .put("response", JSONObject().put("id", "r1"))
        turns.response("response.done", done.optJSONObject("response"))
        playback.event(done)
        turns.turn(JSONObject().put("type", "hatch.voice.turn_settled")
            .put("response_message_id", JSONObject.NULL).put("async_handoffs_pending", 0))

        // Unidentified settlement keeps turns.busy true for deduplication, while turns.working is false.
        assertTrue(turns.busy)
        assertFalse(turns.working)
        assertFalse(isVoiceReplyBusy(turns, playback))
        assertTrue(overallDue(305_000, 300_000, isVoiceReplyBusy(turns, playback), graceMs))
    }
}

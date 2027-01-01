package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class UserSpeechListenerTest {
    private val transcription = "conversation.item.input_audio_transcription"
    private val heard = mutableListOf<String>()
    private val listener = object : UserSpeechListener {
        override fun onSpeechStarted(itemId: String) { heard += "started:$itemId" }
        override fun onSpeechStopped(itemId: String) { heard += "stopped:$itemId" }
        override fun onTranscriptDelta(itemId: String, text: String) { heard += "delta:$itemId:$text" }
        override fun onTranscriptDone(itemId: String, text: String) { heard += "done:$itemId:$text" }
    }

    private fun feed(type: String, vararg fields: Pair<String, Any>) =
        listener.onServerEvent(JSONObject(mapOf("type" to type, *fields)))

    @Test fun reportsAnUtteranceInServerOrder() {
        feed("input_audio_buffer.speech_started", "item_id" to "a")
        feed("$transcription.delta", "item_id" to "a", "delta" to "hello")
        feed("$transcription.delta", "item_id" to "a", "delta" to " there")
        feed("input_audio_buffer.speech_stopped", "item_id" to "a")
        feed("$transcription.completed", "item_id" to "a", "transcript" to "hello there")
        assertEquals(
            listOf("started:a", "delta:a:hello", "delta:a: there", "stopped:a", "done:a:hello there"), heard,
        )
    }

    @Test fun nothingRecognizedIsAnEmptyText() {
        feed("$transcription.failed", "item_id" to "a")
        feed("$transcription.completed", "item_id" to "b")
        assertEquals(listOf("done:a:", "done:b:"), heard)
    }

    @Test fun ignoresOtherAndMalformedEvents() {
        feed("response.output_audio_transcript.delta", "item_id" to "a", "delta" to "x")
        feed("$transcription.delta", "delta" to "x")
        feed("$transcription.delta", "item_id" to "a", "delta" to 5)
        feed("$transcription.delta", "item_id" to "a", "delta" to "")
        feed("input_audio_buffer.speech_started", "item_id" to 5)
        assertEquals(emptyList<String>(), heard)
    }
}

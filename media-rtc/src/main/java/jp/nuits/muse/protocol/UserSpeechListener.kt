package jp.nuits.muse.protocol

import org.json.JSONObject

/** What the server hears of the caller, with the item IDs of the server. Keep callbacks short. */
interface UserSpeechListener {
    fun onSpeechStarted(itemId: String) {}
    fun onSpeechStopped(itemId: String) {}

    /** The next piece of the text, often while the caller is still talking. */
    fun onTranscriptDelta(itemId: String, text: String) {}

    /** The whole text, or an empty one if nothing was recognized. It can arrive after Muse starts to reply. */
    fun onTranscriptDone(itemId: String, text: String) {}
}

/** Other events, and those without a valid item ID, are ignored. */
internal fun UserSpeechListener.onServerEvent(event: JSONObject) {
    val item = ReplyGate.identifier(event.opt("item_id")) ?: return
    when (event.opt("type")) {
        "input_audio_buffer.speech_started" -> onSpeechStarted(item)
        "input_audio_buffer.speech_stopped" -> onSpeechStopped(item)
        "conversation.item.input_audio_transcription.delta" -> {
            val text = event.opt("delta") as? String
            if (!text.isNullOrEmpty()) onTranscriptDelta(item, text)
        }
        "conversation.item.input_audio_transcription.completed" ->
            onTranscriptDone(item, (event.opt("transcript") as? String).orEmpty())
        "conversation.item.input_audio_transcription.failed" -> onTranscriptDone(item, "")
    }
}

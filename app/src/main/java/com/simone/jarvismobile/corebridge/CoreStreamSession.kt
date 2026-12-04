package com.simone.jarvismobile.corebridge

import kotlinx.serialization.json.Json

/** One serialized OkHttp listener's stream. Socket EOF is not proof of a protocol DONE event. */
internal class CoreStreamSession(
    private val requestId: String,
    private val json: Json,
) {
    private var terminal = false

    fun onFrame(data: String): JarvisCoreStreamChunk? {
        if (terminal) return null
        val event = try {
            json.decodeFromString(CoreSseEvent.serializer(), data)
        } catch (_: IllegalArgumentException) {
            return onFailure("stream_invalid_event")
        }
        if (event.requestId != requestId) return onFailure("stream_request_id_mismatch")
        return mapSseEventToChunk(event)?.also { if (it.done) terminal = true }
    }

    fun onClose(): JarvisCoreStreamChunk? = onFailure("stream_closed_before_terminal")

    fun onFailure(reason: String): JarvisCoreStreamChunk? {
        if (terminal) return null
        terminal = true
        return JarvisCoreStreamChunk(requestId, done = true, error = reason)
    }
}

/**
 * Translates one real jarvis-protocol/main `/v1/ai/stream` SSE event into
 * the app-internal [JarvisCoreStreamChunk] shape — `null` means "nothing to
 * relay for this event" (only `start` today). Pulled out of
 * [JarvisCoreClientImpl] as a pure, Android-free function so it is directly
 * unit-testable without an `OkHttpClient`/`SettingsRepository`/`Context`.
 */
internal fun mapSseEventToChunk(event: CoreSseEvent): JarvisCoreStreamChunk? = when (event.type) {
    CoreSseEventType.START -> null
    CoreSseEventType.TOKEN -> JarvisCoreStreamChunk(event.requestId, delta = event.content.orEmpty())
    CoreSseEventType.DONE -> JarvisCoreStreamChunk(event.requestId, done = true)
    CoreSseEventType.ERROR -> JarvisCoreStreamChunk(event.requestId, done = true, error = event.error ?: "remote_error")
}

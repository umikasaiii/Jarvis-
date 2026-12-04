package com.simone.jarvismobile.corebridge

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreStreamSessionTest {
    private fun session() = CoreStreamSession("r1", Json { ignoreUnknownKeys = true })
    private val start = """{"type":"start","requestId":"r1","targetUsed":"FAST"}"""
    private val token = """{"type":"token","requestId":"r1","content":"Ciao"}"""

    @Test fun prematureCloseAfterTokensIsAnErrorRatherThanSuccess() {
        val session = session()
        assertNull(session.onFrame(start))
        assertEquals("Ciao", session.onFrame(token)?.delta)
        val result = session.onClose()!!
        assertEquals("stream_closed_before_terminal", result.error)
        assertTrue(result.done)
        assertNull(session.onClose())
    }

    @Test fun normalDoneIsNotFollowedByAnErrorOrMoreText() {
        val session = session()
        session.onFrame(start)
        session.onFrame(token)
        val result = session.onFrame("""{"type":"done","requestId":"r1"}""")!!
        assertTrue(result.done)
        assertNull(result.error)
        assertNull(session.onFrame(token))
        assertNull(session.onClose())
        assertNull(session.onFailure("late_failure"))
    }

    @Test fun malformedEventDoesNotBecomeAnswerText() {
        val session = session()
        val result = session.onFrame("not a protocol frame")!!
        assertEquals("", result.delta)
        assertEquals("stream_invalid_event", result.error)
        assertTrue(result.done)
        assertNull(session.onClose())
    }

    @Test fun mismatchedRequestIdDoesNotBecomeAnswerText() {
        val session = session()
        val result = session.onFrame(token.replace("r1", "r2"))!!
        assertEquals("r1", result.requestId)
        assertEquals("", result.delta)
        assertEquals("stream_request_id_mismatch", result.error)
        assertTrue(result.done)
    }

    @Test fun serverErrorIsTerminalEvenWhenTheSocketAlsoFails() {
        val session = session()
        val result = session.onFrame("""{"type":"error","requestId":"r1","error":"backend_unavailable"}""")!!
        assertEquals("backend_unavailable", result.error)
        assertTrue(result.done)
        assertNull(session.onFailure("late_failure"))
    }
}

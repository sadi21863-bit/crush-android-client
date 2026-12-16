package com.crush.mobile.ui.screens.chat

import com.crush.mobile.data.crush.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Phase 4 split: the stateless resume picker. A session with content wins over
 * a newer empty one (the old bug resumed blank threads); an all-empty list
 * falls back to the newest; an empty list resumes nothing.
 */
class SessionGatewayTest {

    private fun s(id: String, msgs: Int, updated: Long) =
        Session(id = id, messageCount = msgs, updatedAt = updated)

    @Test
    fun `a session with content beats a newer empty session`() {
        val picked = SessionGateway.pickResumeSession(
            listOf(s("content", msgs = 3, updated = 10L), s("empty", msgs = 0, updated = 99L))
        )
        assertEquals("content", picked?.id)
    }

    @Test
    fun `the newest session with content wins`() {
        val picked = SessionGateway.pickResumeSession(
            listOf(s("old", msgs = 2, updated = 5L), s("new", msgs = 4, updated = 20L))
        )
        assertEquals("new", picked?.id)
    }

    @Test
    fun `with no content at all the newest empty session is resumed`() {
        val picked = SessionGateway.pickResumeSession(
            listOf(s("a", msgs = 0, updated = 1L), s("b", msgs = 0, updated = 2L))
        )
        assertEquals("b", picked?.id)
    }

    @Test
    fun `an empty list resumes nothing`() {
        assertNull(SessionGateway.pickResumeSession(emptyList()))
    }
}

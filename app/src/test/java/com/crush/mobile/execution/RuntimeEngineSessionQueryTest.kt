package com.crush.mobile.execution

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2 production wiring (2026-12-12): the admission rules of the LIVE engine
 * query. Each test pins a condition under which the honest answer is "the
 * engine cannot say" - and the rule that none of them may ever surface as a
 * session observation (absence), because [EngineSessionEvidence] turns absence
 * into NO_EVIDENCE and the reconciler would then claim LOST.
 */
class RuntimeEngineSessionQueryTest {

    private fun query(
        generationNow: Long = 5L,
        alive: Boolean = true,
        sessionList: List<EngineSessionSnapshot> = listOf(
            EngineSessionSnapshot(id = "s1", isBusy = true, messageCount = 3)
        ),
        messageList: List<EngineMessageView> = listOf(
            EngineMessageView(role = "assistant", finishReason = "end_turn")
        ),
    ) = RuntimeEngineSessionQuery(
        instanceKeyForToken = { token -> if (token == "legacy") "" else "p12345678" },
        engineAliveFor = { alive },
        currentGeneration = { _ -> generationNow },
        workspaceIdForPath = RuntimeEngineSessionQuery::workspaceIdForPath,
        loadSessions = { _, _ -> sessionList },
        loadMessages = { _, _, _ -> messageList },
    )

    @Test
    fun `a run from an older engine generation throws instead of answering`() = runTest {
        val e = runCatching {
            query(generationNow = 6L).session("legacy", "/ws", "s1", generation = 5L)
        }.exceptionOrNull()
        assertTrue(e is IllegalStateException)
        assertTrue(e!!.message!!.contains("session unprovable"))
    }

    @Test
    fun `a run with no recorded generation fails closed`() = runTest {
        val e = runCatching {
            query().session("legacy", "/ws", "s1", generation = null)
        }.exceptionOrNull()
        assertTrue(e is IllegalStateException)
    }

    @Test
    fun `an engine that is not alive throws - cold start proves nothing`() = runTest {
        val e = runCatching {
            query(alive = false).session("legacy", "/ws", "s1", generation = 5L)
        }.exceptionOrNull()
        assertTrue(e is IllegalStateException)
        assertTrue(e!!.message!!.contains("not running"))
    }

    @Test
    fun `a live current engine answers with the session snapshot`() = runTest {
        val snap = query().session("legacy", "/ws", "s1", generation = 5L)
        assertEquals("s1", snap?.id)
        assertEquals(true, snap?.isBusy)
    }

    @Test
    fun `a session missing from the live engine's listing is null, not invented`() = runTest {
        val snap = query(sessionList = emptyList()).session("legacy", "/ws", "s1", generation = 5L)
        assertNull(snap)
    }

    @Test
    fun `messages are bounded to the requested tail`() = runTest {
        val three = listOf(
            EngineMessageView("user"),
            EngineMessageView("assistant", finishReason = "end_turn"),
            EngineMessageView("tool"),
        )
        val got = query(messageList = three)
            .messages("legacy", "/ws", "s1", limit = 2, generation = 5L)
        assertEquals(listOf("assistant", "tool"), got.map { it.role })
    }

    @Test
    fun `workspace ids match the manager's path derivation`() {
        // The engine keys a workspace by PATH; WorkspaceManager.open sends
        // UUID.nameUUIDFromBytes(path). The query must ask about the SAME id.
        assertEquals(
            java.util.UUID.nameUUIDFromBytes("/storage/emulated/0/proj".toByteArray()).toString(),
            RuntimeEngineSessionQuery.workspaceIdForPath("/storage/emulated/0/proj"),
        )
    }
}

package com.crush.mobile.ui.screens.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T2A-05 (V2 plan §5.4.2, Appendix C.2/C.3): the pure draft gate, the
 * permission mapping, and the host-effect partition.
 */
class ChatDispatchTest {

    @Test
    fun `a disabled composer dispatches nothing and starts nothing`() {
        var starts = 0
        var sent: ChatAction? = null

        val accepted = ChatDispatch.draft(
            text = "blocked",
            canType = false,
            prewarm = false,
            startEngine = { starts++ },
            send = { sent = it },
        )

        assertFalse(accepted)
        assertEquals(0, starts)
        assertNull(sent)
    }

    @Test
    fun `prewarm off starts the engine once and dispatches once`() {
        var starts = 0
        var sent: ChatAction? = null

        val accepted = ChatDispatch.draft(
            text = "hello",
            canType = true,
            prewarm = false,
            startEngine = { starts++ },
            send = { sent = it },
        )

        assertTrue(accepted)
        assertEquals(1, starts)
        assertEquals(ChatAction.DraftChanged("hello"), sent)
    }

    @Test
    fun `prewarm on dispatches without a redundant start`() {
        var starts = 0
        var sent: ChatAction? = null

        val accepted = ChatDispatch.draft(
            text = "hello",
            canType = true,
            prewarm = true,
            startEngine = { starts++ },
            send = { sent = it },
        )

        assertTrue(accepted)
        assertEquals(0, starts)
        assertEquals(ChatAction.DraftChanged("hello"), sent)
    }

    @Test
    fun `the three permission actions map to exactly three decisions`() {
        assertEquals(
            PermissionDecision(allow = true, forSession = false),
            ChatDispatch.permissionDecision(ChatAction.AllowOnce("p1")),
        )
        assertEquals(
            PermissionDecision(allow = true, forSession = true),
            ChatDispatch.permissionDecision(ChatAction.AllowForSession("p1")),
        )
        assertEquals(
            PermissionDecision(allow = false, forSession = false),
            ChatDispatch.permissionDecision(ChatAction.DenyPermission("p1")),
        )
        assertNull(ChatDispatch.permissionDecision(ChatAction.Send))
    }

    @Test
    fun `StartEngine is ViewModel-owned and never a permission decision`() {
        assertNull(ChatDispatch.hostEffect(ChatAction.StartEngine))
        assertNull(ChatDispatch.permissionDecision(ChatAction.StartEngine))
    }

    @Test
    fun `the review action returns its explicit destination`() {
        assertEquals(
            ChatHostEffect.Navigate(HostDestination.Review),
            ChatDispatch.hostEffect(ChatAction.OpenReview),
        )
    }

    @Test
    fun `the recovered-run entry navigates to Diagnostics`() {
        assertEquals(
            ChatHostEffect.Navigate(HostDestination.Diagnostics),
            ChatDispatch.hostEffect(ChatAction.OpenDiagnostics),
        )
    }

    @Test
    fun `ViewModel-owned actions have no host effect and no permission decision`() {
        val viewModelOwned = listOf(
            ChatAction.DraftChanged("x"),
            ChatAction.Send,
            ChatAction.Stop,
            ChatAction.NewChat,
            ChatAction.StartEngine,
            ChatAction.OpenSessions,
            ChatAction.OpenModels,
            ChatAction.SelectModel("m"),
            ChatAction.ReloadModels,
            ChatAction.SelectSession("s"),
            ChatAction.DeleteSession("s"),
            ChatAction.ReleaseQuestion,
            ChatAction.Retry("x"),
        )

        viewModelOwned.forEach { action ->
            assertNull("hostEffect for $action", ChatDispatch.hostEffect(action))
            assertNull("permissionDecision for $action", ChatDispatch.permissionDecision(action))
        }
    }

    private enum class Owner { Content, Dispatch, ContentDispatch, DraftGate }

    private data class LedgerRow(
        val n: Int,
        val element: String,
        val owner: Owner,
        val actions: List<ChatAction> = emptyList(),
    )

    @Test
    fun `the 23-row interaction ledger is complete and every row is owned`() {
        val rows = listOf(
            LedgerRow(1, "Top bar leading", Owner.ContentDispatch, listOf(ChatAction.OpenSessions)),
            LedgerRow(2, "New chat", Owner.Dispatch, listOf(ChatAction.NewChat)),
            // Today one tap both opens the sheet and fetches the catalogue;
            // the split contract names both effects, and ReloadModels has no
            // separate row of its own.
            LedgerRow(
                3,
                "Model chip",
                Owner.ContentDispatch,
                listOf(ChatAction.OpenModels, ChatAction.ReloadModels),
            ),
            LedgerRow(4, "Retry", Owner.Dispatch, listOf(ChatAction.Retry("prior"))),
            LedgerRow(5, "File changes panel", Owner.Dispatch, listOf(ChatAction.OpenReview)),
            LedgerRow(6, "Permission dismiss", Owner.Dispatch, listOf(ChatAction.DenyPermission("p1"))),
            LedgerRow(7, "Allow once", Owner.Dispatch, listOf(ChatAction.AllowOnce("p1"))),
            LedgerRow(8, "Always", Owner.Dispatch, listOf(ChatAction.AllowForSession("p1"))),
            LedgerRow(9, "Deny", Owner.Dispatch, listOf(ChatAction.DenyPermission("p1"))),
            LedgerRow(10, "Question dismiss", Owner.Dispatch, listOf(ChatAction.ReleaseQuestion)),
            LedgerRow(11, "Question Deny", Owner.Dispatch, listOf(ChatAction.ReleaseQuestion)),
            LedgerRow(12, "Question Dismiss", Owner.Dispatch, listOf(ChatAction.ReleaseQuestion)),
            LedgerRow(13, "Draft change", Owner.DraftGate, listOf(ChatAction.DraftChanged("x"))),
            LedgerRow(14, "Send", Owner.Dispatch, listOf(ChatAction.Send)),
            LedgerRow(15, "Stop", Owner.Dispatch, listOf(ChatAction.Stop)),
            LedgerRow(16, "IME send", Owner.Dispatch, listOf(ChatAction.Send)),
            LedgerRow(17, "Session pick", Owner.ContentDispatch, listOf(ChatAction.SelectSession("s"))),
            LedgerRow(18, "Session delete", Owner.Dispatch, listOf(ChatAction.DeleteSession("s"))),
            LedgerRow(19, "Sheet New chat", Owner.ContentDispatch, listOf(ChatAction.NewChat)),
            LedgerRow(20, "Sheet Review", Owner.Dispatch, listOf(ChatAction.OpenReview)),
            LedgerRow(21, "Sheet dismiss", Owner.Content),
            LedgerRow(22, "Model pick", Owner.ContentDispatch, listOf(ChatAction.SelectModel("m"))),
            LedgerRow(23, "Model sheet dismiss", Owner.Content),
        )

        assertEquals(23, rows.size)
        assertEquals((1..23).toList(), rows.map { it.n })
        assertEquals(
            "interaction ledger elements must stay in document order",
            rows.map { it.element },
            rows.sortedBy { it.n }.map { it.element },
        )

        val ledgerActions = rows.flatMap { it.actions }
        // One representative per distinct chat action in the ledger: 16. The
        // retired handoff sheet/bar actions are gone with that subsystem; the
        // two former shell sheet actions (Settings, Projects) moved in V2-3.
        assertEquals(16, ledgerActions.distinct().size)

        rows.filter { it.actions.isEmpty() }.forEach { row ->
            assertTrue(
                "row ${row.n} (${row.element}) has no action but is not content-only",
                row.owner == Owner.Content,
            )
        }

        val viewModelOwned = listOf(
            ChatAction.DraftChanged("x"),
            ChatAction.Send,
            ChatAction.Stop,
            ChatAction.NewChat,
            ChatAction.StartEngine,
            ChatAction.OpenSessions,
            ChatAction.OpenModels,
            ChatAction.SelectModel("m"),
            ChatAction.ReloadModels,
            ChatAction.SelectSession("s"),
            ChatAction.DeleteSession("s"),
            ChatAction.ReleaseQuestion,
            ChatAction.Retry("x"),
        )

        ledgerActions.forEach { action ->
            val hosted = ChatDispatch.hostEffect(action)
            val permission = ChatDispatch.permissionDecision(action)
            when {
                hosted != null -> assertTrue("$action must not map to None", hosted != ChatHostEffect.None)
                permission != null -> Unit
                else -> assertTrue(
                    "$action is unowned: no host effect, no permission, not a ViewModel command",
                    viewModelOwned.any { it::class == action::class },
                )
            }
        }

        // Appendix C.3 effect table: one host continuation in the ledger,
        // three permission decisions, twelve ViewModel commands. Diagnostics is
        // a host continuation with its own dedicated reference test above; no
        // ledger row names it.
        val distinct = ledgerActions.distinct()
        assertEquals(1, distinct.count { ChatDispatch.hostEffect(it) != null })
        assertEquals(3, distinct.count { ChatDispatch.permissionDecision(it) != null })
        assertEquals(
            12,
            distinct.count {
                ChatDispatch.hostEffect(it) == null &&
                    ChatDispatch.permissionDecision(it) == null
            },
        )
    }
}

package com.crush.mobile.ui.screens.chat

import com.crush.mobile.data.api.LiveZenModel
import com.crush.mobile.data.crush.Session
import com.crush.mobile.data.crush.SubAgentReport
import com.crush.mobile.domain.file.FileChangeSet
import com.crush.mobile.engine.EngineState
import com.crush.mobile.execution.CancellationState
import com.crush.mobile.execution.ExecutionLifecycle
import com.crush.mobile.execution.ExecutionTarget
import com.crush.mobile.execution.ExecutionView
import com.crush.mobile.execution.InteractionState
import com.crush.mobile.execution.ObservationState
import com.crush.mobile.project.ProjectRef
import com.google.gson.JsonParser
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T2A-01 (V2 plan §6.3): the Chat projection is deterministic, total, and
 * Android-free. Plain JUnit, no Robolectric runner.
 */
class ChatViewStateTest {

    @Test
    fun `projection is deterministic for equal inputs`() {
        val tool = ToolActivity(
            id = "call-1",
            name = "bash",
            args = "{}",
            // A finish flag without a result is still RUNNING: the projection
            // must not settle a call the app never saw finish (T2A-01).
            state = ToolState.RUNNING,
            output = "",
        )
        val report = SubAgentReport(label = "scout", output = "done", failed = false, model = "m1")
        val state = ChatUiState(
            messages = listOf(
                ChatMessage(
                    id = "m1",
                    role = "assistant",
                    text = "hello",
                    tools = listOf(tool),
                    reports = listOf(report),
                ),
            ),
            models = listOf(LiveZenModel("m1", "Model One", isFree = true)),
            selectedModel = "m1",
            input = "hello",
            engineReady = true,
        )
        val inputs = ChatHostInputs(
            snapshotReady = true,
            providerDisplayName = "OpenCode Zen",
        )

        val first = state.toViewState(inputs)
        assertEquals(first, state.toViewState(inputs))
        assertEquals(tool, first.transcript.toolsByCallId["call-1"])
        assertTrue(first.transcript.toolsByCallId.getValue("call-1").isRunning)
        assertEquals(listOf(report), first.transcript.reports)
    }

    @Test
    fun `the projection is total over empty and missing inputs`() {
        val states = listOf(
            ChatUiState(),
            ChatUiState(messages = emptyList(), sessions = emptyList(), models = emptyList()),
            ChatUiState(selectedModel = "", modelsError = "fetch failed"),
            ChatUiState(
                messages = listOf(ChatMessage("m", "user", "hi")),
                activeSessionId = "gone",
                sessions = emptyList(),
            ),
            ChatUiState(fileChanges = null, pendingPermission = null, pendingQuestion = null),
            ChatUiState(handoffSheet = null, handoffProjects = emptyList(), handoffResumeHint = null),
        )
        val hosts = listOf(
            ChatHostInputs(),
            ChatHostInputs(snapshotReady = true),
            ChatHostInputs(
                binding = BindingKind.ChatPool,
                instanceKey = "chat",
                engineStateKey = "chat",
                snapshotReady = true,
            ),
            ChatHostInputs(
                binding = BindingKind.Project,
                projectLabel = null,
                instanceKey = "p1",
                engineStateKey = "",
                snapshotReady = true,
            ),
        )

        states.forEach { state ->
            hosts.forEach { host ->
                val view = state.toViewState(host)
                assertEquals(state.phase, view.run.phase)
                assertEquals(host.binding, view.binding.kind)
                assertEquals(
                    view.composer.canType && view.composer.canSend,
                    view.composer.canSubmitViaIme,
                )
            }
        }

        val empty = ChatUiState().toViewState(ChatHostInputs())
        assertEquals("New chat", empty.session.label)
        assertEquals(EngineReadiness.Starting, empty.run.readiness)
        assertTrue(empty.transcript.messages.isEmpty())
        assertTrue(empty.transcript.toolsByCallId.isEmpty())
        assertTrue(empty.transcript.reports.isEmpty())
        assertNull(empty.transcript.fileChanges)
        assertNull(empty.transcript.fileChangesLabel)
        assertNull(empty.model.selected)
        assertFalse(empty.composer.canSend)
        assertTrue(empty.composer.canType) // prewarm off: the field opens the engine
    }

    @Test
    fun `an absent selected model keeps its id and is not an error`() {
        val selected = ChatUiState(
            selectedModel = "ghost-model",
            models = emptyList(),
            modelsError = null,
        ).toViewState(ChatHostInputs()).model.selected!!

        assertEquals("ghost-model", selected.id)
        assertEquals("ghost-model", selected.displayName)
        assertFalse(selected.presentInCatalogue)
        assertEquals(FreeMarker.Hidden, selected.freeMarker)
        assertNull(selected.supportsImages)
    }

    @Test
    fun `a present selected model uses the catalogue name and image fact`() {
        val selected = ChatUiState(
            selectedModel = "m1",
            models = listOf(LiveZenModel("m1", "Display One", isFree = true, supportsImages = true)),
        ).toViewState(ChatHostInputs()).model.selected!!

        assertEquals("m1", selected.id)
        assertEquals("Display One", selected.displayName)
        assertTrue(selected.presentInCatalogue)
        assertTrue(selected.supportsImages == true)
    }

    @Test
    fun `null file changes are not rendered as zero changes`() {
        val none = ChatUiState(fileChanges = null).toViewState(ChatHostInputs())
        assertNull(none.transcript.fileChanges)
        assertNull(none.transcript.fileChangesLabel)

        val honest = ChatUiState(
            fileChanges = FileChangeSet(
                sessionId = null,
                diffs = emptyList(),
                unreadable = listOf("gone.txt"),
                snapshotUnavailable = true,
                capturedAtMs = 0,
            ),
        ).toViewState(ChatHostInputs())
        assertTrue(honest.transcript.fileChangesLabel!!.contains("unreadable"))
        assertTrue(honest.transcript.fileChangesLabel.contains("no before-image"))
    }

    @Test
    fun `the session list projects the unavailable query state`() {
        // Finding 11: the sheet needs this fact to avoid rendering an
        // unqueried empty list as "No chats yet".
        val view = ChatUiState(sessionsUnavailable = true).toViewState(ChatHostInputs())
        assertTrue(view.session.list.unavailable)
        assertFalse(view.session.list.loading)
        assertTrue(view.session.list.items.isEmpty())
    }

    @Test
    fun `session label follows the active title then falls back honestly`() {
        val active = ChatUiState(
            sessions = listOf(Session(id = "s1", title = "Plan chat")),
            activeSessionId = "s1",
        ).toViewState(ChatHostInputs())
        assertEquals("Plan chat", active.session.label)
        assertTrue(active.session.list.items.single().isActive)

        assertEquals(
            "Chat",
            ChatUiState(messages = listOf(ChatMessage("m", "user", "hi"))).toViewState(ChatHostInputs()).session.label,
        )
        assertEquals("New chat", ChatUiState().toViewState(ChatHostInputs()).session.label)
    }

    @Test
    fun `a question view carries its title and drops the raw payload`() {
        val question = PendingQuestion(
            id = "q1",
            raw = JsonParser.parseString("""{"id":"q1","question":"Choose a path"}"""),
        )
        val view = ChatUiState(pendingQuestion = question).toViewState(ChatHostInputs())

        assertEquals("q1", view.gate.question!!.id)
        assertEquals("Choose a path", view.gate.question.title)
    }

    @Test
    fun `a parsed question batch survives projection while the raw payload is dropped`() {
        val batch = AskBatch(
            batchId = "b1",
            prompts = listOf(
                AskPrompt(
                    id = "q1",
                    kind = AskKind.SINGLE_CHOICE,
                    text = "Which file?",
                    choices = listOf(AskChoice("c1", "A.kt"), AskChoice("c2", "B.kt")),
                )
            ),
            confirmTitle = "Ready?",
        )
        val question = PendingQuestion(
            id = "b1",
            raw = JsonParser.parseString(
                """{"id":"b1","questions":[{"id":"q1","type":"single_choice",
                   "question":"Which file?","choices":[{"id":"c1","label":"A.kt"}]}]}"""
            ),
            batch = batch,
        )

        val view = ChatUiState(pendingQuestion = question).toViewState(ChatHostInputs())

        assertEquals(batch, view.gate.question!!.batch)
        assertEquals("Which file?", view.gate.question.title)
        assertEquals("Ready?", view.gate.question.batch!!.confirmTitle)
    }

    @Test
    fun `handoff resume state and destinations survive projection`() {
        val hint = HandoffResumeHint(
            handoffId = "h1",
            targetSessionId = "s2",
            targetLabel = "Project B",
        )
        val destination = ProjectRef(
            id = UUID.randomUUID(),
            label = "Project B",
            repoDir = File("build/test-tmp/project-b"),
        )
        val view = ChatUiState(
            handoffProjects = listOf(destination),
            handoffNotice = "not dispatched",
            handoffResumeHint = hint,
        ).toViewState(ChatHostInputs())

        assertNull(view.handoff.sheet)
        assertEquals(listOf(destination), view.handoff.destinations)
        assertEquals("not dispatched", view.handoff.notice)
        assertEquals(hint, view.handoff.resume)
    }

    @Test
    fun `the header status is derived from readiness, not the stale phase`() {
        // F-E: the phase was measured 18 minutes stale while the engine was
        // gone. Readiness comes from the same snapshot as the binding, so a
        // ready engine must never render "connecting to agent".
        val view = ChatUiState(
            phase = "connecting to agent",
            engineReady = true,
        ).toViewState(ChatHostInputs(snapshotReady = true))

        assertEquals(EngineReadiness.Ready, view.run.readiness)
        assertEquals("ready", view.run.statusLabel(BindingKind.Legacy))
    }

    @Test
    fun `a failed engine keeps its reason in the header`() {
        val view = ChatUiState(phase = "engine failed: no port").toViewState(
            ChatHostInputs(
                snapshotReady = true,
                instanceKey = "",
                engineStateKey = "",
                engineState = EngineState.Failed("no port", willRetry = false),
            )
        )

        assertEquals(EngineReadiness.Failed, view.run.readiness)
        assertEquals("engine failed: no port", view.run.statusLabel(BindingKind.Legacy))
    }

    @Test
    fun `a chat pool binding keeps its no-tools hint with the status`() {
        val view = ChatUiState(engineReady = true).toViewState(
            ChatHostInputs(binding = BindingKind.ChatPool, snapshotReady = true)
        )

        assertEquals("Crush Chat - no tools \u00b7 ready", view.run.statusLabel(BindingKind.ChatPool))
        assertEquals("Crush Chat - no tools \u00b7 ready", view.binding.headerStatus(view.run))
    }

    @Test
    fun `project identity stays in the header on a populated Code chat`() {
        val named = ChatUiState(engineReady = true).toViewState(
            ChatHostInputs(
                binding = BindingKind.Project,
                projectLabel = "notes-app",
                snapshotReady = true,
            )
        )
        assertEquals("notes-app \u00b7 ready", named.binding.headerStatus(named.run))

        val unnamed = ChatUiState(engineReady = true).toViewState(
            ChatHostInputs(
                binding = BindingKind.Project,
                projectLabel = null,
                snapshotReady = true,
            )
        )
        assertEquals("Project \u00b7 ready", unnamed.binding.headerStatus(unnamed.run))
    }

    @Test
    fun `the empty state never calls a prewarm-off cold start broken`() {
        val copy = ChatUiState(phase = "engine stopped").toViewState(
            ChatHostInputs(prewarm = false, snapshotReady = true)
        ).emptyCopy()

        assertEquals("Start a conversation", copy.title)
        assertTrue(copy.body.contains("starts when you begin typing"))
        assertFalse(copy.body.contains("engine stopped"))
    }

    @Test
    fun `the empty state reports a settled failure and a recoverable agent`() {
        val failed = ChatUiState(phase = "engine failed: no port").toViewState(
            ChatHostInputs(
                snapshotReady = true,
                engineState = EngineState.Failed("no port", willRetry = false),
            )
        ).emptyCopy()
        assertEquals("Agent unavailable", failed.title)
        assertEquals("engine failed: no port", failed.body)

        val recoverable = ChatUiState(
            recoverable = true,
            phase = "agent not ready: drift",
        ).toViewState(ChatHostInputs(snapshotReady = true)).emptyCopy()
        assertEquals("Agent needs attention", recoverable.title)
        assertTrue(recoverable.body.contains("retry"))
    }

    @Test
    fun `a live engine with no callable model shows the verdict, not starting forever`() {
        val verdict = "None of the models OpenCode Go lists can be called right now " +
            "(12 retired, 1 not enabled for this key)."

        val copy = ChatUiState(
            engineReady = false,
            modelsError = verdict,
            phase = verdict,
        ).toViewState(
            ChatHostInputs(prewarm = true, snapshotReady = true)
        ).emptyCopy()

        assertEquals("Model unavailable", copy.title)
        assertEquals(verdict, copy.body)
        assertFalse(copy.body.contains("Starting the agent"))
    }

    @Test
    fun `a ready chat pool empty state says tools are off`() {
        val copy = ChatUiState(engineReady = true).toViewState(
            ChatHostInputs(
                binding = BindingKind.ChatPool,
                snapshotReady = true,
                prewarm = true,
            )
        ).emptyCopy()

        assertEquals("Start a conversation", copy.title)
        assertTrue(copy.body.contains("tools are off"))
    }

    @Test
    fun `the catalogue loading fact is projected`() {
        assertTrue(
            ChatUiState(modelsLoading = true).toViewState(ChatHostInputs())
                .model.catalogue.loading
        )
        assertFalse(
            ChatUiState().toViewState(ChatHostInputs())
                .model.catalogue.loading
        )
    }

    @Test
    fun `start is hidden on the seed and on a confirmed Running sample for this instance`() {
        val stopped = ChatUiState().toViewState(ChatHostInputs())
        assertFalse(stopped.run.engineStartable)

        val running = ChatUiState(engineReady = true).toViewState(
            ChatHostInputs(
                snapshotReady = true,
                instanceKey = "p1",
                engineStateKey = "p1",
                engineState = EngineState.Running(123, 1, "{}", 10L),
            )
        )
        assertFalse(running.run.engineStartable)
    }

    @Test
    fun `start is offered for every non-Running state of the bound instance`() {
        val states = listOf(
            EngineState.Stopped,
            EngineState.Starting(1),
            EngineState.Failed("boom"),
        )
        states.forEach { state ->
            val view = ChatUiState().toViewState(
                ChatHostInputs(
                    snapshotReady = true,
                    instanceKey = "p1",
                    engineStateKey = "p1",
                    engineState = state,
                )
            )
            assertTrue("expected a start lever for $state", view.run.engineStartable)
        }
    }

    @Test
    fun `a key mismatch biases toward offering the start lever`() {
        val view = ChatUiState().toViewState(
            ChatHostInputs(
                snapshotReady = true,
                instanceKey = "p2",
                engineStateKey = "p1",
                engineState = EngineState.Running(123, 1, "{}", 10L),
            )
        )
        assertTrue(view.run.engineStartable)
    }

    @Test
    fun `a named start refusal is projected verbatim`() {
        val view = ChatUiState(engineStartError = "at most 2 live projects")
            .toViewState(ChatHostInputs(snapshotReady = true))
        assertEquals("at most 2 live projects", view.run.engineStartError)
    }

    @Test
    fun `recovered outcomes are honestly labelled and never claimed active`() {
        val views = listOf(
            recovered(ExecutionLifecycle.SEND_AMBIGUOUS, "recovery:send_ambiguous"),
            recovered(ExecutionLifecycle.UNKNOWN, "recovery:evidence_unavailable"),
            recovered(ExecutionLifecycle.COMPLETED, "history:completed"),
        ).toRecoveredOutcomes()

        assertEquals(3, views.size)
        assertEquals("send unclear", views[0].statusLabel)
        assertTrue(views[0].requiresUserAction)
        assertFalse(views[0].active)
        assertEquals("unknown - evidence incomplete", views[1].statusLabel)
        assertFalse("an unknown outcome must not be displayed as lost", views[1].statusLabel == "lost")
        assertTrue(views[1].detached)
        assertEquals("completed", views[2].statusLabel)
        assertFalse(views[2].requiresUserAction)
    }

    @Test
    fun `the recovered-run line keeps every honest qualifier`() {
        val view = recovered(ExecutionLifecycle.UNKNOWN, "recovery:evidence_unavailable")
            .let { listOf(it) }
            .toRecoveredOutcomes()
            .single()

        val line = view.displayLine()

        assertTrue(line.startsWith("Recovered run: unknown - evidence incomplete"))
        assertTrue(line.contains("detached from current engine"))
        assertTrue(line.contains("your decision needed"))
        assertTrue(line.contains("not active work"))
        assertTrue(line.contains("recovery:evidence_unavailable"))
    }

    @Test
    fun `a dismissed recovered run disappears without touching the others`() {
        val views = listOf(
            recovered(ExecutionLifecycle.UNKNOWN, "recovery:evidence_unavailable", id = "keep-me"),
            recovered(ExecutionLifecycle.SEND_AMBIGUOUS, "recovery:send_ambiguous", id = "dismiss-me"),
        ).toRecoveredOutcomes()
        val keep = views[0].id
        val dismissed = views[1].id

        val visible = views.withoutAcknowledged(setOf(dismissed))

        assertEquals(listOf(keep), visible.map { it.id })
        assertEquals(2, views.size) // dismissal never mutates the projection source
    }

    @Test
    fun `an empty dismissal set keeps every recovered run`() {
        val views = listOf(
            recovered(ExecutionLifecycle.UNKNOWN, "recovery:evidence_unavailable"),
        ).toRecoveredOutcomes()

        assertEquals(views, views.withoutAcknowledged(emptySet()))
    }

    @Test
    fun `a confirmed cancellation is never rendered as successful completion`() {
        val cancelled = recovered(ExecutionLifecycle.COMPLETED, "confirmed_cancelled")
        val success = recovered(ExecutionLifecycle.COMPLETED, "confirmed_completion")
        val views = listOf(cancelled, success).toRecoveredOutcomes()

        assertEquals("Cancelled", views[0].statusLabel)
        assertFalse(views[0].statusLabel == "completed")
        assertEquals("completed", views[1].statusLabel)
        assertTrue(cancelled.isCancelled)
        assertFalse(success.isCancelled)
    }

    @Test
    fun `recovered outcomes reach the presentation state`() {
        val outcome = RecoveredOutcomeView(
            id = "e1",
            statusLabel = "send unclear",
            detail = "recovery:send_ambiguous",
            detached = true,
            requiresUserAction = true,
            active = false,
        )
        val view = ChatUiState().toViewState(
            ChatHostInputs(snapshotReady = true, recoveredOutcomes = listOf(outcome))
        )
        assertEquals(listOf(outcome), view.notice.recovered)
    }

    private fun recovered(
        lifecycle: ExecutionLifecycle,
        reason: String,
        id: String = "e",
    ) = com.crush.mobile.execution.ExecutionView(
        executionId = id,
        runId = "r",
        target = com.crush.mobile.execution.ExecutionTarget("p1", "ws", "s"),
        lifecycle = lifecycle,
        interaction = com.crush.mobile.execution.InteractionState.NONE,
        observation = com.crush.mobile.execution.ObservationState.DETACHED,
        cancellation = com.crush.mobile.execution.CancellationState.NOT_REQUESTED,
        epoch = 0L,
        lastObservedProgressAt = 0L,
        reasonCode = reason,
        recovered = true,
    )

    @Test
    fun `the projection source imports no Android or forbidden packages`() {
        val source = findSource()
        val imports = source.readLines().filter { it.trimStart().startsWith("import ") }
        val forbidden = listOf("android.", "androidx.compose.", "java.io", "java.text", "java.util.TimeZone")

        forbidden.forEach { prefix ->
            assertFalse(
                "ChatViewState.kt must not import $prefix: $imports",
                imports.any { it.contains(prefix) },
            )
        }
        assertFalse(
            "the projection must not read the wall clock",
            source.readText().contains("System.currentTimeMillis"),
        )
    }

    @Test
    fun `a cancelled completed run projects as Cancelled not completed`() {
        val base = ExecutionView(
            executionId = "e1",
            runId = "r1",
            target = ExecutionTarget("p", "ws", "s"),
            lifecycle = ExecutionLifecycle.COMPLETED,
            interaction = InteractionState.NONE,
            observation = ObservationState.DETACHED,
            cancellation = CancellationState.NOT_REQUESTED,
            epoch = 1L,
            lastObservedProgressAt = 1L,
            reasonCode = "confirmed_cancelled",
        )
        val outcomes = listOf(
            base,
            base.copy(executionId = "e2", reasonCode = "done"),
        ).toRecoveredOutcomes()

        assertEquals("Cancelled", outcomes[0].statusLabel)
        assertEquals("completed", outcomes[1].statusLabel)
    }

    private fun findSource(): File {
        var dir: File? = File(System.getProperty("user.dir").orEmpty()).absoluteFile
        while (dir != null) {
            val fromModule = File(dir, "src/main/java/com/crush/mobile/ui/screens/chat/ChatViewState.kt")
            if (fromModule.isFile) return fromModule
            val fromRoot = File(dir, "app/src/main/java/com/crush/mobile/ui/screens/chat/ChatViewState.kt")
            if (fromRoot.isFile) return fromRoot
            dir = dir.parentFile
        }
        error("ChatViewState.kt not found above ${System.getProperty("user.dir")}")
    }
}

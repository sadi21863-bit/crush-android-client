package com.crush.mobile.ui.screens.chat

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T2B1-03 (V2 plan §6.3): the two sheets `ChatContent` owns (sessions and
 * models), rendered from fabricated state only.
 *
 * V2-4 changed the recorded gap on the active session: it now carries a check,
 * the word "Current" and `stateDescription = "Current chat"`. Delete is still
 * NOT confirmed (baseline flow 13, pre-existing; pinned, not fixed).
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h1600dp")
class ChatContentSheetsTest {

    @get:Rule
    val compose = createComposeRule()

    private fun selectedState(value: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)

    private fun setContent(
        state: ChatViewState,
        actions: MutableList<ChatAction> = mutableListOf(),
    ) {
        compose.setContent {
            ChatContent(
                state = state,
                onAction = { actions += it },
            )
        }
    }

    private fun openSessionSheet() {
        compose.onNodeWithContentDescription("Open chats list").performClick()
        compose.waitForIdle()
    }

    private fun openModelSheet() {
        compose.onNodeWithContentDescription("Choose model").performClick()
        compose.waitForIdle()
    }

    // ------------------------------------------------------------ sessions

    @Test
    fun `the session sheet names the surface it belongs to and lists its rows`() {
        val sessions = listOf(
            SessionItem(
                id = "s2",
                label = "Newer chat",
                isActive = false,
                isBusy = false,
                messageCount = 4,
                cost = 0.12,
                updatedAt = 1_700_000_000_000L,
            ),
            SessionItem(
                id = "s1",
                label = "Active chat",
                isActive = true,
                isBusy = false,
                messageCount = 8,
                cost = 0.0,
                updatedAt = 1_700_000_000_000L,
            ),
        )
        setContent(
            ChatFixtures.view(
                sessionId = "s1",
                surface = "Project - notes-app",
                sessions = sessions,
            )
        )
        openSessionSheet()

        // The label comes from state.session.surface, not from a constant.
        compose.onNodeWithText("Project - notes-app").assertIsDisplayed()
        compose.onNodeWithText("Newer chat").assertIsDisplayed()
        compose.onNodeWithText("Active chat").assertIsDisplayed()

        // V2-4 D4: the active row is no longer colour-only. Exactly one row
        // carries the spoken state, on the SAME merged node as the label (the
        // row is clickable, so the text is merged upward).
        compose.onAllNodes(selectedState("Current chat")).assertCountEquals(1)
        compose.onNode(
            hasText("Active chat") and selectedState("Current chat")
        ).assertExists()
        compose.onNodeWithText("Current").assertIsDisplayed()
    }

    @Test
    fun `picking a session dispatches SelectSession and closes the sheet`() {
        val actions = mutableListOf<ChatAction>()
        setContent(
            ChatFixtures.view(
                sessions = listOf(SessionItem("s2", "Newer chat", isActive = false, isBusy = false))
            ),
            actions,
        )
        openSessionSheet()
        // Opening the sheet is itself an action; the assertions below are
        // about what the ROW tap dispatches.
        actions.clear()

        compose.onNodeWithText("Newer chat").performClick()

        assertEquals(listOf(ChatAction.SelectSession("s2")), actions)
        // The sheet closed: its row is gone.
        compose.onAllNodesWithText("Newer chat").assertCountEquals(0)
    }

    @Test
    fun `delete dispatches immediately with no confirmation`() {
        val actions = mutableListOf<ChatAction>()
        setContent(
            ChatFixtures.view(
                sessions = listOf(SessionItem("s2", "Newer chat", isActive = false, isBusy = false))
            ),
            actions,
        )
        openSessionSheet()
        actions.clear()

        compose.onAllNodesWithContentDescription("Delete chat: Newer chat")[0].performClick()
        compose.waitForIdle()

        // ACCEPTANCE GAP (recorded, pre-existing): the target says delete is
        // confirmed and named. Today it is immediate and the confirmation
        // dialog in SessionSheet is unreachable - baseline flow 13 captured
        // the same behaviour before the extraction.
        compose.onAllNodesWithText("Delete chat?").assertCountEquals(0)
        assertEquals(listOf(ChatAction.DeleteSession("s2")), actions)
    }

    @Test
    fun `an empty session list says why it is empty`() {
        setContent(ChatFixtures.view(sessions = emptyList(), sessionsLoading = false))
        openSessionSheet()

        compose.onNodeWithText("No chats yet").assertIsDisplayed()
        compose.onNodeWithText("Start one and it will appear here.").assertIsDisplayed()
    }

    @Test
    fun `a loading session list says it is loading`() {
        setContent(ChatFixtures.view(sessions = emptyList(), sessionsLoading = true))
        openSessionSheet()

        compose.onNodeWithText("Loading chats...").assertIsDisplayed()
    }

    @Test
    fun `an unavailable session list does not claim the workspace is empty`() {
        // Finding 11: with the engine stopped the app never asked for the
        // list, so the explanatory empty state would be a false claim.
        setContent(
            ChatFixtures.view(sessions = emptyList(), sessionsUnavailable = true)
        )
        openSessionSheet()

        compose.onNodeWithText("Chats aren't available").assertIsDisplayed()
        compose.onAllNodesWithText("No chats yet").assertCountEquals(0)
        compose.onAllNodesWithText("Start one and it will appear here.").assertCountEquals(0)
    }

    @Test
    fun `a cached session list stays visible when the engine is unavailable`() {
        setContent(
            ChatFixtures.view(
                sessions = listOf(
                    SessionItem("s1", "Earlier chat", isActive = false, isBusy = false)
                ),
                sessionsUnavailable = true,
            )
        )
        openSessionSheet()

        compose.onNodeWithText("Earlier chat").assertIsDisplayed()
        compose.onNodeWithText("Showing the last known list. The engine isn't connected.")
            .assertIsDisplayed()
        compose.onAllNodesWithText("Chats aren't available").assertCountEquals(0)
    }

    // --------------------------------------------------------------- models

    @Test
    fun `the model sheet renders provider, selection, and free badge`() {
        val models = listOf(
            ModelItem(id = "glm-5.2", displayName = "GLM 5.2", isFree = false, supportsImages = false),
            ModelItem(id = "kimi-k2-free", displayName = "Kimi K2", isFree = true, supportsImages = false),
        )
        setContent(
            ChatFixtures.view(
                selectedModel = SelectedModelView(
                    id = "glm-5.2",
                    displayName = "GLM 5.2",
                    presentInCatalogue = true,
                    freeMarker = FreeMarker.Hidden,
                    supportsImages = false,
                ),
                models = models,
            )
        )

        openModelSheet()

        compose.onNodeWithText(
            "Live list from OpenCode Zen. FREE marks a model listed at no cost."
        ).assertIsDisplayed()
        // The top bar also carries the selected display name, so the sheet row
        // is asserted through its selected semantics; the bare text appears
        // twice (top bar + row).
        compose.onAllNodesWithText("GLM 5.2").assertCountEquals(2)
        compose.onNodeWithText("Kimi K2").assertIsDisplayed()
        // The selected row is announced, and only it.
        compose.onAllNodes(selectedState("selected")).assertCountEquals(1)
        compose.onNode(hasText("GLM 5.2") and selectedState("selected")).assertExists()
    }

    @Test
    fun `picking a model dispatches SelectModel and closes the sheet`() {
        val actions = mutableListOf<ChatAction>()
        setContent(
            ChatFixtures.view(
                selectedModel = SelectedModelView(
                    id = "glm-5.2",
                    displayName = "GLM 5.2",
                    presentInCatalogue = true,
                    freeMarker = FreeMarker.Hidden,
                    supportsImages = false,
                ),
                models = listOf(
                    ModelItem("glm-5.2", "GLM 5.2", isFree = false, supportsImages = false),
                    ModelItem("kimi-k2-free", "Kimi K2", isFree = true, supportsImages = false),
                ),
            ),
            actions,
        )

        openModelSheet()
        actions.clear()

        compose.onNodeWithText("Kimi K2").performClick()

        assertEquals(listOf(ChatAction.SelectModel("kimi-k2-free")), actions)
    }

    @Test
    fun `a catalogue error is rendered inside the model sheet`() {
        setContent(
            ChatFixtures.view(
                selectedModel = SelectedModelView(
                    id = "glm-5.2",
                    displayName = "GLM 5.2",
                    presentInCatalogue = true,
                    freeMarker = FreeMarker.Hidden,
                    supportsImages = false,
                ),
                modelsError = "catalogue fetch failed",
            )
        )

        openModelSheet()

        compose.onNodeWithText("catalogue fetch failed").assertIsDisplayed()
    }

    @Test
    fun `a model fetch in flight says it is loading`() {
        setContent(
            ChatFixtures.view(
                selectedModel = SelectedModelView(
                    id = "glm-5.2",
                    displayName = "GLM 5.2",
                    presentInCatalogue = true,
                    freeMarker = FreeMarker.Hidden,
                    supportsImages = false,
                ),
                models = emptyList(),
                modelsLoading = true,
            )
        )

        openModelSheet()

        compose.onNodeWithText("Loading models...").assertIsDisplayed()
        compose.onAllNodesWithText("No models listed").assertCountEquals(0)
    }

    @Test
    fun `a selected model outside the live list is named with a reload affordance`() {
        val actions = mutableListOf<ChatAction>()
        setContent(
            ChatFixtures.view(
                selectedModel = SelectedModelView(
                    id = "ghost-model",
                    displayName = "Ghost",
                    presentInCatalogue = false,
                    freeMarker = FreeMarker.Hidden,
                    supportsImages = null,
                ),
                models = listOf(
                    ModelItem("glm-5.2", "GLM 5.2", isFree = false, supportsImages = false)
                ),
            ),
            actions,
        )

        openModelSheet()
        actions.clear()

        compose.onNodeWithText(
            "ghost-model isn't in the current list. It stays selected until you " +
                "choose another model."
        ).assertIsDisplayed()
        compose.onAllNodesWithText("Reload")[0].performClick()
        compose.waitForIdle()

        assertEquals(listOf(ChatAction.ReloadModels), actions)
    }
}

package com.crush.mobile.ui.screens.chat

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.crush.mobile.data.crush.CrushApi
import com.crush.mobile.data.crush.WorkspaceManager
import com.crush.mobile.di.AppContainer
import com.crush.mobile.engine.EngineInstanceId
import com.crush.mobile.engine.EngineRunGeneration
import com.crush.mobile.util.AppLog
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A3/X1 lost-ack follow-through on the real ViewModel + CrushApi/MockWebServer:
 * failed/`resolved=false` answer POST is only cleared when the proven yes_no
 * textual read-back confirms the exact answer; otherwise the dialog stays open
 * with the explicit ambiguous-submission notice and no automatic retry.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class QuestionLostAckHarnessTest {

    private lateinit var app: Application
    private lateinit var server: MockWebServer
    private lateinit var container: AppContainer
    private lateinit var vm: ChatViewModel
    private lateinit var vmStore: ViewModelStore
    private val key = "p-question-lostack"
    private val requests = CopyOnWriteArrayList<String>()
    private val gson = Gson()

    @Volatile private var answerStatus: Int = 200
    @Volatile private var answerBody: String = """{"resolved":true}"""
    @Volatile private var historyBody: String = "[]"

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        AppLog.init(app)
        deleteProjectsDb()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requests += "${request.method} $path"
                return when {
                    request.method == "POST" && path.contains("/questions/answer") ->
                        MockResponse().setResponseCode(answerStatus).setBody(answerBody)
                    request.method == "GET" && path.contains("/sessions/") &&
                        path.endsWith("/messages") ->
                        MockResponse().setResponseCode(200).setBody(historyBody)
                    request.method == "GET" && path.contains("/filetracker/files") ->
                        MockResponse().setResponseCode(200).setBody("[]")
                    else -> MockResponse().setResponseCode(200).setBody("{}")
                }
            }
        }
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        container = AppContainer(app)
        val manager = WorkspaceManager(
            CrushApi(server.port, baseUrlOverride = base),
            EngineRunGeneration(EngineInstanceId(key)),
        )
        manager.seedFreshWorkspaceForTest("ws-1")
        vmStore = ViewModelStore()
        vm = ViewModelProvider(
            vmStore,
            ChatViewModel.Factory(app, container, key),
        )[ChatViewModel::class.java]
        vm.prepareBoundSessionForTest(
            manager = manager,
            port = server.port,
            workspaceId = "ws-1",
            sessionId = "sess-1",
            apiFactory = { CrushApi(it, baseUrlOverride = base) },
        )
    }

    @After
    fun tearDown() {
        vmStore.clear()
        runCatching { container.shutdown() }
        server.shutdown()
    }

    private fun deleteProjectsDb() {
        val db = app.getDatabasePath("projects.db")
        listOf(db, File(db.path + "-wal"), File(db.path + "-shm"), File(db.path + "-journal"))
            .forEach { runCatching { it.delete() } }
    }

    private fun seedQuestion(batch: AskBatch) {
        val toolCallId = "call_q1"
        vm.seedPendingQuestionForTest(
            PendingQuestion(
                id = batch.batchId,
                raw = JsonParser.parseString("""{"id":"${batch.batchId}"}"""),
                batch = batch,
                sessionId = "sess-1",
                toolCallId = toolCallId,
            ),
        )
    }

    private fun yesNoBatch() = AskBatch(
        batchId = "batch-1",
        prompts = listOf(AskPrompt("q1", AskKind.YES_NO, "Continue?")),
    )

    private fun choiceBatch() = AskBatch(
        batchId = "batch-1",
        prompts = listOf(
            AskPrompt(
                "q1",
                AskKind.SINGLE_CHOICE,
                "Which?",
                choices = listOf(AskChoice("c1", "A"), AskChoice("c2", "B")),
            )
        ),
    )

    private fun historyJson(toolCallId: String, content: String): String =
        """[{"role":"tool","parts":[{"type":"tool_result","data":{
            "tool_call_id":"$toolCallId","name":"question","is_error":false,
            "content":${gson.toJson(content)}}}]}]"""

    private fun awaitUntil(message: String, timeoutMs: Long = 8_000L, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            Thread.sleep(10L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        org.junit.Assert.assertTrue(message, cond())
    }

    private fun awaitSettled() {
        awaitUntil("question operation must settle") {
            val st = vm.state.value
            st.pendingQuestion == null ||
                (st.questionError != null && st.questionOperation == null)
        }
    }

    private fun answerPosts() = requests.count { it.startsWith("POST ") && it.contains("/questions/answer") }
    private fun historyGets() = requests.count { it.startsWith("GET ") && it.contains("/messages") }

    @Test
    fun `resolved true clears the dialog without read-back`() {
        seedQuestion(yesNoBatch())
        answerStatus = 200
        answerBody = """{"resolved":true}"""
        vm.submitQuestion(listOf(AskAnswerDraft("q1", yes = true)))
        awaitSettled()
        assertNull(vm.state.value.pendingQuestion)
        assertNull(vm.state.value.questionError)
        assertEquals(1, answerPosts())
        assertEquals(0, historyGets())
    }

    @Test
    fun `lost ack confirmed by yes_no textual read-back clears the dialog`() {
        seedQuestion(yesNoBatch())
        answerStatus = 500
        answerBody = """{"message":"connection dropped"}"""
        historyBody = historyJson("call_q1", "Q1: Continue?\nUser answered: yes")
        vm.submitQuestion(listOf(AskAnswerDraft("q1", yes = true)))
        awaitSettled()
        assertNull(vm.state.value.pendingQuestion)
        assertNull(vm.state.value.questionError)
        assertEquals(1, answerPosts())
        assertEquals(1, historyGets())
    }

    @Test
    fun `lost ack without read-back proof stays open with explicit ambiguous outcome`() {
        seedQuestion(yesNoBatch())
        answerStatus = 500
        answerBody = """{"message":"connection dropped"}"""
        historyBody = "[]"
        vm.submitQuestion(listOf(AskAnswerDraft("q1", yes = true)))
        awaitSettled()
        assertNotNull("dialog must stay open until the outcome is proven", vm.state.value.pendingQuestion)
        assertEquals(ANSWER_AMBIGUOUS_NOTICE, vm.state.value.questionError)
        assertNull(vm.state.value.questionOperation)
        assertEquals("no automatic retry", 1, answerPosts())
        assertEquals(1, historyGets())
    }

    @Test
    fun `resolved false with mismatching read-back stays ambiguous`() {
        seedQuestion(yesNoBatch())
        answerStatus = 200
        answerBody = """{"resolved":false}"""
        historyBody = historyJson("call_q1", "Q1: Continue?\nUser answered: no")
        vm.submitQuestion(listOf(AskAnswerDraft("q1", yes = true)))
        awaitSettled()
        assertNotNull(vm.state.value.pendingQuestion)
        assertEquals(ANSWER_AMBIGUOUS_NOTICE, vm.state.value.questionError)
        assertEquals(1, answerPosts())
    }

    @Test
    fun `resolved false but matching read-back confirms prior application`() {
        seedQuestion(yesNoBatch())
        answerStatus = 200
        answerBody = """{"resolved":false}"""
        historyBody = historyJson("call_q1", "Q1: Continue?\nUser answered: yes")
        vm.submitQuestion(listOf(AskAnswerDraft("q1", yes = true)))
        awaitSettled()
        assertNull(vm.state.value.pendingQuestion)
        assertNull(vm.state.value.questionError)
        assertEquals(1, answerPosts())
        assertEquals(1, historyGets())
    }

    @Test
    fun `multi-choice lost ack stays ambiguous without assuming a read-back shape`() {
        seedQuestion(choiceBatch())
        answerStatus = 500
        answerBody = """{"message":"connection dropped"}"""
        // Even a matching textual history must not confirm an unproven shape.
        historyBody = historyJson("call_q1", "User answered: yes")
        vm.submitQuestion(listOf(AskAnswerDraft("q1", selectedIds = listOf("c1"))))
        awaitSettled()
        assertNotNull(vm.state.value.pendingQuestion)
        assertEquals(ANSWER_AMBIGUOUS_NOTICE, vm.state.value.questionError)
        assertEquals(1, answerPosts())
        assertEquals("unsupported shape must not even query history", 0, historyGets())
    }
}

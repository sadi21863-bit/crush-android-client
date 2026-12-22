package com.crush.mobile.data.crush

import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** X1 F3: `/questions/answer` returns `{"resolved":bool}`; parse it, never drop it. */
class QuestionAnswerApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: CrushApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = CrushApi(port = server.port, baseUrlOverride = server.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() = server.shutdown()

    private fun body() = QuestionAnswer(
        batchRequestId = "batch-1",
        responses = listOf(QuestionResponse(questionId = "q1", yes = true)),
    )

    @Test
    fun `answer POST returns engine resolved true and false verbatim`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"resolved":true}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"resolved":false}"""))

        assertTrue(api.answerQuestions("ws-1", body()).resolved)
        assertFalse(api.answerQuestions("ws-1", body()).resolved)

        val first = server.takeRequest()
        assertEquals("POST", first.method)
        assertEquals("/v1/workspaces/ws-1/questions/answer", first.path)
        val sent = first.body.readUtf8()
        assertTrue(sent.contains("\"batch_request_id\":\"batch-1\""))
        assertTrue(sent.contains("\"request_id\":\"q1\""))
        assertTrue(sent.contains("\"yes\":true"))
    }

    @Test
    fun `non-2xx answer is an IOException not a success`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"message":"boom"}"""))
        try {
            api.answerQuestions("ws-1", body())
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("HTTP 500"))
        }
    }

    @Test
    fun `malformed answer body is an IOException so caller can report ambiguous`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("not-json"))
        try {
            api.answerQuestions("ws-1", body())
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("malformed body") || e.message!!.contains("empty body"))
        }
    }
}

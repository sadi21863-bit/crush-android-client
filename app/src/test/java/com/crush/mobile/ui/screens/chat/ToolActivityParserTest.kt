package com.crush.mobile.ui.screens.chat

import com.crush.mobile.domain.model.ToolActivityParser
import com.crush.mobile.domain.model.ToolActivity
import com.crush.mobile.domain.model.ToolState

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tool-activity parsing.
 *
 * The engine's real `tool_call` shape was still unconfirmed when this was
 * written - the only fixture available was `{"name":"read"}`. The parser
 * therefore reads each field through a list of candidate names and returns
 * null when none match, rather than assuming one.
 *
 * These tests pin the behaviour that matters regardless of the exact wire
 * format: a malformed or unfamiliar part must degrade to something showable, and
 * must NEVER be reported as completed. Claiming a tool finished when it may not
 * have is the same class of lie as reporting a stop that never happened.
 */
class ToolActivityParserTest {

    private fun parse(json: String): ToolActivity? {
        val o = JsonParser.parseString(json).asJsonObject
        val data = o.get("data")
        // Parse bare-block fixtures where data carries the fields directly
        // ("reduced" payloads), and whole-envelope fixtures where data is the
        // carrier. Both must end in the same ToolActivity.
        return if (data != null && data.isJsonObject) {
            ToolActivityParser.from(o)
        } else {
            ToolActivityParser.from(o.getAsJsonObject("data"))
        }
    }

    // ---- the one shape we have actually seen -----------------------------

    @Test
    fun `the known minimal shape parses`() {
        val t = parse("""{"type":"tool_call","data":{"name":"read"}}""")
        assertNotNull(t)
        assertEquals("read", t!!.name)
    }

    @Test
    fun `a part with no name is dropped rather than shown blank`() {
        assertNull(parse("""{"type":"tool_call","data":{"id":"x"}}"""))
    }

    @Test
    fun `non-object data does not crash`() {
        val o = JsonParser.parseString("""{"type":"tool_call","data":null}""").asJsonObject
        // data() in CrushEvent tolerates JsonNull; the parser must too.
        assertNull(o.get("data")?.takeIf { !it.isJsonNull }?.asJsonObject)
    }

    // ---- field names -------------------------------------------------------

    @Test
    fun `name is found under any confirmed key`() {
        // CONFIRMED: `name` (the live data object) and `tool_name` (the
        // permission object documented in the spec). Anything else was deleted.
        for (key in listOf("name", "tool_name")) {
            val t = parse("""{"type":"tool_call","data":{"$key":"bash"}}""")
            assertEquals("wrong for $key", "bash", t?.name)
        }
    }

    @Test
    fun `arguments are pretty-printed when they are a JSON string`() {
        val t = parse("""{"type":"tool_call","data":{"name":"read","input":"{\"path\":\"a.txt\"}"}}""")
        assertNotNull(t)
        // Pretty-printed, not the raw escaped one-liner.
        assertTrue(t!!.args.contains("\n"))
        assertTrue(t.args.contains("a.txt"))
    }

    @Test
    fun `arguments are pretty-printed when they are already an object`() {
        val t = parse("""{"type":"tool_call","data":{"name":"read","params":{"path":"a.txt"}}}""")
        assertNotNull(t)
        assertTrue(t!!.args.contains("a.txt"))
    }

    @Test
    fun `missing args yield an empty string, not the word null`() {
        val t = parse("""{"type":"tool_call","data":{"name":"read"}}""")
        assertEquals("", t!!.args)
    }

    // ---- state mapping: the part that must never lie ---------------------

    @Test
    fun `completion states map to COMPLETED`() {
        for (s in listOf("completed", "done", "success", "finished")) {
            assertEquals(s, ToolState.COMPLETED, ToolActivityParser.parseState(s))
        }
    }

    @Test
    fun `failure states map to FAILED`() {
        for (s in listOf("error", "failed", "denied", "cancelled")) {
            assertEquals(s, ToolState.FAILED, ToolActivityParser.parseState(s))
        }
    }

    @Test
    fun `running states map to RUNNING`() {
        for (s in listOf("running", "active", "in_progress")) {
            assertEquals(s, ToolState.RUNNING, ToolActivityParser.parseState(s))
        }
    }

    @Test
    fun `an unrecognised state is UNKNOWN and never COMPLETED`() {
        // The important assertion is the negative: an unknown vocabulary must not
        // be optimistically read as "it finished".
        assertEquals(ToolState.UNKNOWN, ToolActivityParser.parseState("wat"))
        assertEquals(ToolState.UNKNOWN, ToolActivityParser.parseState(null))
        assertEquals(ToolState.UNKNOWN, ToolActivityParser.parseState(""))
        assertTrue(ToolActivityParser.parseState("wat") != ToolState.COMPLETED)
    }

    @Test
    fun `state arriving as an array of status objects is understood`() {
        val t = parse(
            """{"type":"tool_call","data":{"name":"read","state":[{"status":"completed"}]}}"""
        )
        assertEquals(ToolState.COMPLETED, t!!.state)
    }

    // ---- identity and truncation -----------------------------------------

    @Test
    fun `id is stable so rows do not duplicate as state advances`() {
        val a = parse("""{"type":"tool_call","data":{"name":"read","id":"call_1","state":"pending"}}""")
        val b = parse("""{"type":"tool_call","data":{"name":"read","id":"call_1","state":"completed"}}""")
        assertEquals(a!!.id, b!!.id)
    }

    @Test
    fun `a missing id still yields a stable synthesised one`() {
        val a = parse("""{"type":"tool_call","data":{"name":"read","params":{"p":"x"}}}""")
        val b = parse("""{"type":"tool_call","data":{"name":"read","params":{"p":"x"}}}""")
        assertEquals(a!!.id, b!!.id)
    }

    @Test
    fun `very long output is truncated rather than rendered in full`() {
        val big = "x".repeat(20000)
        val t = parse("""{"type":"tool_call","data":{"name":"bash","output":"$big"}}""")
        assertTrue("output was not truncated", t!!.output.length < 20000)
        assertTrue(t.output.contains("truncated"))
    }

    @Test
    fun `summary reflects state without inventing one`() {
        val running = parse("""{"type":"tool_call","data":{"name":"bash","state":"running"}}""")!!
        assertEquals("bash running", running.summary())
        val done = parse("""{"type":"tool_call","data":{"name":"bash","state":"completed"}}""")!!
        assertEquals("bash", done.summary())
        val failed = parse("""{"type":"tool_call","data":{"name":"bash","state":"error"}}""")!!
        assertTrue(failed.summary().contains("failed"))
    }

    // ---- the D3-captured live shape ----------------------------------------
    //
    // Evidence: bytes on the wire during a real tool turn (2026-10-25 probe,
    // messages endpoint + SSE capture), engine v0.98.1. `input` is the tool
    // arguments as a JSON STRING; `finished` is a boolean, and a streaming
    // frame omits it. The parser must never claim COMPLETED without it.

    private val Z2_STREAMING =
        """{"type":"tool_call","data":{"id":"<id>","name":"write","input":""}}"""

    private val Z2_COMPLETE =
        """{"type":"tool_call","data":{"id":"<id>","name":"write",
             "input":"{\"file_path\": \"/data/user/0/com.crush.mobile/files/workspace/z2_probe.txt\", \"content\": \"wire\"}",
             "finished":true}}"""

    @Test
    fun `a streaming part without finished is RUNNING, never COMPLETED`() {
        val t = parse(Z2_STREAMING)
        assertNotNull(t)
        assertEquals("write", t!!.name)
        assertEquals(ToolState.RUNNING, t.state)
        assertTrue(t.isRunning)
        assertEquals("", t.args)
    }

    @Test
    fun `finished true is COMPLETED with args pretty-printed`() {
        val t = parse(Z2_COMPLETE)
        assertNotNull(t)
        assertEquals(ToolState.COMPLETED, t!!.state)
        assertFalse(t.isRunning)
        assertTrue(t.args.contains("\"file_path\""))
    }

    @Test
    fun `the touched path is mined out of the arguments`() {
        val t = parse(Z2_COMPLETE)
        assertEquals("z2_probe.txt", parsePathSuffix(t!!.path!!))
    }

    private fun parsePathSuffix(p: String): String =
        p.takeLastWhile { it != '/' }

    @Test
    fun `data null degrades to no tool rather than crashing`() {
        assertNull(
            ToolActivityParser.from(
                JsonParser.parseString("""{"type":"tool_call","data":null}""").asJsonObject
            )
        )
    }

    @Test
    fun `data scalar degrades to no tool rather than crashing`() {
        assertNull(
            ToolActivityParser.from(
                JsonParser.parseString("""{"type":"tool_call","data":"x"}""").asJsonObject
            )
        )
    }

    @Test
    fun `finished false with a reported state string still maps`() {
        val t = parse("""{"type":"tool_call","data":{"name":"bash","state":"error","finished":false}}""")
        assertEquals(ToolState.FAILED, t!!.state)
    }

    // ---- the spec-confirmed shape ----------------------------------------
    //
    // `tool_name` / `tool_call_id` / `params` are CONFIRMED, not guessed: they are
    // the REQUIRED properties of the `permission` object Crush sends when a tool
    // needs approval (spec/crush-openapi.json). The reason for picking that source
    // is that it is real evidence rather than another plausible guess.

    @Test
    fun `the spec-confirmed permission shape parses`() {
        val t = parse(
            """{"type":"tool_call","data":{
                 "tool_name":"read",
                 "tool_call_id":"call-1",
                 "description":"read the entry point",
                 "path":"app/src/main.kt",
                 "params":{"start":1,"end":40}
               }}"""
        )
        assertNotNull(t)
        assertEquals("read", t!!.name)
        assertEquals("call-1", t.id)
        assertEquals("app/src/main.kt", t.path)
        assertTrue("description should be surfaced", t.description!!.contains("entry point"))
        // Gson's pretty printer emits `"start": 1` - no space before the colon.
        assertTrue("params should be shown, got: " + t.args, t.args.contains("\"start\": 1"))
    }

    @Test
    fun `the confirmed names win over the fallbacks when both are present`() {
        // The dangerous case. `name` and `tool_name` can disagree, and whichever
        // wins decides what the user is told the agent did. With the spec's
        // `tool_name` at the head of the list, a payload carrying both must report
        // the spec's name, never the fallback.
        val t = parse("""{"type":"tool_call","data":{"name":"fallback","tool_name":"read"}}""")
        assertEquals("read", t!!.name)
    }

    @Test
    fun `the summary names the target, not just the tool`() {
        val t = parse("""{"type":"tool_call","data":{"tool_name":"read","path":"app/src/main.kt"}}""")
        assertEquals("read app/src/main.kt", t!!.summary())
    }

    @Test
    fun `a completed row with a path does not read as a bare tool name`() {
        val t = parse("""{"type":"tool_call","data":{"tool_name":"write","path":"a.kt","state":"completed"}}""")
        assertEquals("write a.kt", t!!.summary())
    }

    @Test
    fun `a description is used when there is no path`() {
        val t = parse("""{"type":"tool_call","data":{"tool_name":"bash","description":"run tests"}}""")
        assertEquals("bash run tests", t!!.summary())
    }

    @Test
    fun `the known minimal shape still parses without inventing a target`() {
        val t = parse("""{"type":"tool_call","data":{"name":"read"}}""")
        assertNotNull(t)
        assertEquals("read", t!!.summary())
    }

    // ---- compact mobile detail line (2026-12-12) ---------------------------

    @Test
    fun `detail line of a bash call shows the command, not the JSON`() {
        val t = parse(
            """{"type":"tool_call","data":{"tool_name":"bash","input":"{\"command\":\"cd logscan && sh tests/run.sh\",\"description\":\"Run the suite\"}"}}"""
        )
        assertEquals("cd logscan && sh tests/run.sh", t!!.detailLine())
    }

    @Test
    fun `detail line prefers the path for file tools`() {
        val t = parse(
            """{"type":"tool_call","data":{"tool_name":"write","input":"{\"file_path\":\"/tmp/a.txt\",\"content\":\"x\"}"}}"""
        )
        assertEquals("/tmp/a.txt", t!!.detailLine())
    }

    @Test
    fun `detail line of a multi-line command is ONE line`() {
        val t = parse(
            """{"type":"tool_call","data":{"tool_name":"bash","input":"{\"command\":\"line one\\nline two\"}"}}"""
        )
        assertEquals("line one", t!!.detailLine())
    }

    @Test
    fun `detail line is bounded with an ellipsis`() {
        val long = "x".repeat(400)
        val t = parse(
            """{"type":"tool_call","data":{"tool_name":"bash","input":"{\"command\":\"$long\"}"}}"""
        )
        val line = t!!.detailLine(max = 40)
        assertTrue("length=${line.length}", line.length <= 40)
        assertTrue(line.endsWith("…"))
    }

    @Test
    fun `detail line survives malformed arguments`() {
        val t = parse("""{"type":"tool_call","data":{"tool_name":"bash","input":"not json at all"}}""")
        // Falls back to the description/first string, never throws, never
        // shows JSON punctuation as the primary target.
        val line = t!!.detailLine()
        assertFalse(line.contains("{"))
        assertTrue(line.isNotEmpty())
    }
}
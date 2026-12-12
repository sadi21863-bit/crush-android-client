package com.crush.mobile.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3 (2026-12-10): the identity predicate that authorises killing an orphaned
 * engine child. This is the dangerous decision in the whole recovery path - a
 * false positive kills a healthy process - so it is pinned as a pure function
 * rather than left to a /proc walk.
 *
 * A candidate is killable ONLY when its cmdline names the engine binary (or
 * libcrush.so) AND contains this instance's exact socket path, and it is never
 * this process. Everything else is "do not touch".
 */
class OrphanEngineIdentityTest {

    private val socket = "/data/user/0/com.crush.mobile/files/crush.sock"

    private fun candidate(
        cmdline: String,
        pid: Int = 4242,
        binary: String = "libcrush.so",
    ) = isOrphanEngineCandidate(cmdline, binary, socket, pid, selfPid = 100)

    @Test
    fun `our engine on our socket is an orphan`() {
        val cmd = "/data/app/~~x/com.crush.mobile/lib/arm64/libcrush.so\u0000server\u0000-H\u0000unix://$socket\u0000-D\u0000/data/user/0/com.crush.mobile/files/workspace\u0000"
        assertTrue(candidate(cmd))
    }

    @Test
    fun `the same engine on a DIFFERENT socket is never killed`() {
        val other = "/data/user/0/com.crush.mobile/files/crush-p12345678.sock"
        val cmd = "/data/app/x/libcrush.so\u0000server\u0000-H\u0000unix://$other\u0000"
        assertFalse(
            "a project engine serving another instance must survive",
            candidate(cmd),
        )
    }

    @Test
    fun `an unrelated process is never killed`() {
        assertFalse(candidate("/system/bin/surfaceflinger\u0000"))
        assertFalse(candidate("/data/app/x/libother.so\u0000--socket=$socket"))
    }

    @Test
    fun `this process is never a candidate`() {
        val cmd = "/data/app/x/libcrush.so\u0000-H\u0000unix://$socket"
        assertFalse(candidate(cmd, pid = 100))
    }

    @Test
    fun `an empty cmdline is never a candidate`() {
        assertFalse(candidate(""))
    }
}



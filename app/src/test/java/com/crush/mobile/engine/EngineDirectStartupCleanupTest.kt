package com.crush.mobile.engine

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.IOException

/** A direct CrushEngine start (no supervisor) must still release the bridge. */
@RunWith(RobolectricTestRunner::class)
class EngineDirectStartupCleanupTest {

    @Test(timeout = 120_000)
    fun `terminal exec failure releases the egress bridge without a supervisor`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val nativeDir = File(context.cacheDir, "direct-startup-native").apply { mkdirs() }
        File(nativeDir, "libcrush.so").apply {
            writeText("stub: spawn is injected\n")
            setExecutable(true)
        }
        context.applicationInfo.nativeLibraryDir = nativeDir.absolutePath

        val engine = CrushEngine(context, "p-direct-startup", idleTimeoutSec = 60)
        assertTrue("precondition: fake binary passes the gate", engine.isBinaryUsable)
        var bridgeUpAtFailure = false
        engine.processStarter = {
            bridgeUpAtFailure = engine.isEgressProxyRunningForTest
            throw IOException("injected exec failure")
        }

        val state = engine.start(timeoutMs = 5_000)
        assertTrue("state must be terminal: $state", state is EngineState.Failed && !state.willRetry)
        assertTrue("precondition: bridge was listening at failure", bridgeUpAtFailure)
        assertFalse("bridge must be released by the direct start path", engine.isEgressProxyRunningForTest)
        assertFalse("no child process was assigned", engine.isAlive())
    }
}

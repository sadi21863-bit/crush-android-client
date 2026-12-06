package com.crush.mobile.data.local

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * A dismissal must reach DISK: one that only lived in the in-process DataStore
 * instance would silently return after the next launch.
 *
 * These tests build a DataStore over an explicit file, so the on-disk bytes can
 * be asserted directly. The production delegate is process-pinned, which makes
 * "a new instance" a weak claim; the real cross-process read-back is
 * device-verified (force-stop + relaunch).
 */
@RunWith(RobolectricTestRunner::class)
class RecoveredAckStoreTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private fun store(): Pair<RecoveredAckStore, File> {
        val file = File(context.filesDir, "datastore/ack-${System.nanoTime()}.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(produceFile = { file })
        return RecoveredAckStore(dataStore) to file
    }

    @Test
    fun `dismissed ids are written to the real preferences file`() = runBlocking {
        val (store, file) = store()
        store.acknowledge(setOf("ack-test-e1", "ack-test-e2"))

        val acknowledged = store.acknowledged.first()
        assertTrue("ack-test-e1" in acknowledged)
        assertTrue("ack-test-e2" in acknowledged)

        // The bytes on disk are what a new process reads. Protobuf preferences
        // store strings verbatim, so the ids are visible without decoding.
        assertTrue("preferences file missing", file.exists())
        val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
        assertTrue("e1 not on disk", bytes.contains("ack-test-e1"))
        assertTrue("e2 not on disk", bytes.contains("ack-test-e2"))
    }

    @Test
    fun `acknowledgements are additive and an empty set is a no-op`() = runBlocking {
        val (store, _) = store()
        store.acknowledge(setOf("ack-test-e3"))
        store.acknowledge(setOf("ack-test-e4"))
        store.acknowledge(emptySet())

        val acknowledged = store.acknowledged.first()

        assertTrue("ack-test-e3" in acknowledged)
        assertTrue("ack-test-e4" in acknowledged)
        // An empty call must not erase earlier dismissals.
        assertTrue(acknowledged.isNotEmpty())
    }
}

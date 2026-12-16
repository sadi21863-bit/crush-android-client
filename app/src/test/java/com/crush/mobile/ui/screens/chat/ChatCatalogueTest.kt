package com.crush.mobile.ui.screens.chat

import com.crush.mobile.data.api.LiveZenModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3 split: one engine-aware catalogue filter for bootstrap and the
 * picker. The engine's /providers payload is ground truth; an absent visible
 * set must never hide everything.
 */
class ChatCatalogueTest {

    private fun model(id: String, images: Boolean = false) =
        LiveZenModel(id = id, name = id, isFree = false, supportsImages = images)

    @Test
    fun `models the engine no longer knows are hidden in catalogue order`() {
        val out = filterEngineCatalogue(
            models = listOf(model("a"), model("retired"), model("b")),
            visibleIds = setOf("b", "a"),
            visionIds = emptySet(),
            label = "test",
        )
        assertEquals(listOf("a", "b"), out.map { it.id })
    }

    @Test
    fun `vision capability is mapped onto the surviving models`() {
        val out = filterEngineCatalogue(
            models = listOf(model("a"), model("retired", images = true), model("b")),
            visibleIds = setOf("a", "b"),
            visionIds = setOf("a", "retired"),
            label = "test",
        )
        assertTrue(out.first { it.id == "a" }.supportsImages)
        assertFalse(out.first { it.id == "b" }.supportsImages)
        assertEquals(2, out.size)
    }

    @Test
    fun `an empty visible set keeps the raw catalogue`() {
        val out = filterEngineCatalogue(
            models = listOf(model("a"), model("b")),
            visibleIds = emptySet(),
            visionIds = setOf("b"),
            label = "test",
        )
        assertEquals(listOf("a", "b"), out.map { it.id })
        assertTrue(out.first { it.id == "b" }.supportsImages)
        assertFalse(out.first { it.id == "a" }.supportsImages)
    }

    @Test
    fun `a missing visible set keeps the raw catalogue`() {
        val out = filterEngineCatalogue(
            models = listOf(model("a")),
            visibleIds = null,
            visionIds = emptySet(),
            label = "test",
        )
        assertEquals(listOf("a"), out.map { it.id })
    }
}

package com.crush.mobile.ui.screens.chat

import com.crush.mobile.data.api.LiveZenModel
import com.crush.mobile.util.AppLog

/**
 * Phase 3 of the ChatViewModel split: the engine-aware catalogue filter that
 * bootstrap and the picker share.
 *
 * The engine's refreshed `/providers` payload is the ground truth of what
 * `agent/init` accepts, so ids the engine no longer knows are hidden from the
 * picker and the probe shortlist. An empty/absent visible set keeps the raw
 * list (a failed boot must not hide everything); vision capability is mapped
 * onto the surviving models.
 */
internal fun filterEngineCatalogue(
    models: List<LiveZenModel>,
    visibleIds: Set<String>?,
    visionIds: Set<String>,
    label: String,
): List<LiveZenModel> {
    val visible = visibleIds?.takeIf { it.isNotEmpty() }
    val filtered = if (visible == null) {
        models
    } else {
        val dropped = models.filter { it.id !in visible }.map { it.id }
        if (dropped.isNotEmpty()) {
            AppLog.w(
                "ChatCatalogue",
                "$label: hiding ${dropped.size} model(s) the engine no longer knows: " +
                    dropped.joinToString(","),
            )
        }
        // Preserve catalogue order: the shortlist assumes it.
        models.filter { it.id in visible }
    }
    return filtered.map { m -> m.copy(supportsImages = m.id in visionIds) }
}

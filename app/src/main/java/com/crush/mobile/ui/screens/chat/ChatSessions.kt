package com.crush.mobile.ui.screens.chat

/**
 * The send path's session-continuity rule (Phase 0.2 of the split research).
 *
 * A session id already held stays valid across a workspace re-attach: the
 * workspace is an attachment handle that comes and goes with the ~30 s reap,
 * while the session is persistent engine state keyed by the workspace cwd.
 * Only a missing id mints a new session; a genuinely lost session is detected
 * from the server's own "session not found" path, never by comparing workspace
 * ids.
 */
internal inline fun heldSessionId(existing: String?, mint: () -> String?): String? =
    existing ?: mint()

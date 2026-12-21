package com.crush.mobile.core.binding

import com.crush.mobile.data.crush.runCatchingNonCancellation
import com.crush.mobile.engine.CrushEngine
import com.crush.mobile.engine.EnginePaths
import com.crush.mobile.engine.EngineState
import com.crush.mobile.engine.EngineSupervisor
import com.crush.mobile.project.ProjectRef
import java.util.UUID

/**
 * S3: WHICH surface the chat/code layer is bound to. The derived instance key
 * stays the single engine selector ("" legacy / [EnginePaths.CHAT_INSTANCE_KEY]
 * chat pool / "p<uuid8>" project row); the binding itself carries the SEMANTICS
 * (a ChatPool session is conversation-only and has no project identity), which
 * the chat feature replays honestly in its phase text and routing.
 *
 * Lives in Core (not in the composition container) so features and ENGINE/run
 * identity code can name the binding without depending on the app layer.
 */
sealed interface EngineBinding {
    data object Legacy : EngineBinding
    data object ChatPool : EngineBinding
    data class Project(val ref: ProjectRef) : EngineBinding
}

/**
 * Phase 2a: a binding and the exact key it resolved to, published together.
 *
 * Top-level (not nested) so the pure projection tests can use it without
 * constructing the Android container.
 */
data class BindingSnapshot(
    val binding: EngineBinding,
    val instanceKey: String,
)

/** Phase 2a: an engine state carrying the instance key it belongs to. */
data class EngineStateSample(
    val instanceKey: String,
    val state: EngineState,
)

/**
 * One RUNTIME BUNDLE per bound engine instance: the engine child, its own
 * supervisor loop, and the instance key that isolates its socket file
 * (`filesDir/crush-<key>.sock`) and its whole engine state tree.
 *
 * The legacy instance ("") stays the process-single engine/supervisor pair,
 * owned by the container.
 */
data class EngineRuntime(
    val instanceKey: String,
    val engine: CrushEngine,
    val supervisor: EngineSupervisor,
)

const val TOKEN_LEGACY = "legacy"
const val TOKEN_CHAT = "chat"
private const val TOKEN_PROJECT_PREFIX = "proj:"

/**
 * P2: what a feature surface says when a binding change had to wait for an
 * unresolved cancellation. Same wording family as the send/stop refusals so the
 * user reads one story.
 */
const val BINDING_BLOCKED_MESSAGE =
    "Please wait - the previous turn is still being stopped on this agent."

/**
 * A2 remediation: convert a PERSISTED binding token back to the REAL engine
 * instance key. The two vocabularies are not interchangeable: tokens are
 * "legacy"/"chat"/"proj:<full uuid>"; instance keys are ""/"chat"/"p<first8>".
 * Never feed a token straight into `ExecutionTarget.instanceKey`.
 */
fun instanceKeyForToken(token: String): String = when (token) {
    TOKEN_LEGACY, "" -> ""
    TOKEN_CHAT -> EnginePaths.CHAT_INSTANCE_KEY
    // Same derivation as the container's instance helper.
    else -> tokenToProjectId(token)?.let { "p" + it.toString().substring(0, 8) } ?: ""
}

/** The persisted form of a binding. Never null - legacy has a token. */
fun bindingToToken(binding: EngineBinding): String = when (binding) {
    is EngineBinding.Legacy -> TOKEN_LEGACY
    is EngineBinding.ChatPool -> TOKEN_CHAT
    is EngineBinding.Project -> "$TOKEN_PROJECT_PREFIX${binding.ref.id}"
}

/**
 * The full project uuid inside a project token, or null for legacy / chat /
 * malformed tokens (nulls are the caller's signal that no row lookup is needed
 * - illegal uuid bytes fail-safe to null via [runCatchingNonCancellation],
 * never throwing).
 */
fun tokenToProjectId(token: String): UUID? =
    if (token.startsWith(TOKEN_PROJECT_PREFIX)) {
        runCatchingNonCancellation {
            UUID.fromString(token.removePrefix(TOKEN_PROJECT_PREFIX))
        }.getOrNull()
    } else {
        null
    }

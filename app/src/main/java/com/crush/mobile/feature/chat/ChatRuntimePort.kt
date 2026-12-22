package com.crush.mobile.feature.chat

import com.crush.mobile.core.binding.BindingSnapshot
import com.crush.mobile.core.binding.EngineBinding
import com.crush.mobile.core.binding.EngineRuntime
import com.crush.mobile.core.binding.EngineStateSample
import com.crush.mobile.data.crush.ConnectionRegistry
import com.crush.mobile.data.local.KeySession
import com.crush.mobile.data.local.RecoveredAckStore
import com.crush.mobile.data.repository.SettingsRepository
import com.crush.mobile.domain.file.ReviewHistory
import com.crush.mobile.engine.EngineState
import com.crush.mobile.execution.ExecutionController
import com.crush.mobile.execution.ExecutionEventAdapter
import com.crush.mobile.execution.ExecutionStore
import com.crush.mobile.execution.RunLeaseRegistry
import com.crush.mobile.project.ProjectRef
import com.crush.mobile.ui.screens.chat.ChatViewModel
import java.util.UUID
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * CHAT -> CORE/APP inversion seam.
 *
 * The Chat feature never imports the composition root (`AppContainer`) or the
 * application class. The APP shell supplies an implementation of this
 * feature-owned port; production wires the process-scoped [AppContainer] in
 * `MainActivity` / `NavGraph`, while tests may pass any implementation.
 *
 * Ownership stays where it was: the implementation owns the engine runtimes,
 * the process-scoped [RunLeaseRegistry], the execution store/controller and the
 * adapter. Chat only observes container-published flows and calls the
 * orchestration entry points the product already used.
 */
interface ChatHostPort {
    /** Engine instance the visible chat surface is bound to. */
    val activeInstanceKey: StateFlow<String>

    /** Engine state of whatever instance the chat layer is bound to. */
    val engineStateForActiveInstance: StateFlow<EngineState>

    /** Unlock counter; Chat retries a blocked bootstrap when it ticks. */
    val keyAvailable: StateFlow<Int>

    /** D7: container-scoped controller for one engine instance. */
    fun chatControllerFor(instanceKey: String): ChatViewModel

    /** True while the instance's run hold is active (used to open live runs). */
    fun holdsActiveRun(instanceKey: String): Boolean
}

/**
 * Engine binding/identity subset used by the Chat controller. Kept separate
 * from [ChatExecutionPort] so the dependency direction stays readable.
 */
interface ChatEnginePort {
    val activeBinding: StateFlow<EngineBinding>
    val activeProjectRef: ProjectRef?
    val bindingBlockedReason: StateFlow<String?>
    val bindingSnapshot: StateFlow<BindingSnapshot>
    val engineStateForKey: StateFlow<EngineStateSample>

    fun projectRefForInstance(instanceKey: String): ProjectRef?
    fun instanceKeyFor(id: UUID): String
    fun runtimeFor(instanceKey: String): EngineRuntime
    fun requestEngineStart(instanceKey: String): String?
    fun engineGenerationOf(instanceKey: String): Long
    suspend fun restoreLastBinding()
    fun setActiveProject(ref: ProjectRef?): Boolean
    fun isRunInFlight(instanceKey: String): Boolean
}

/**
 * Process-scoped execution collaborators the Chat controller orchestrates
 * through. Every object is owned by the APP composition root; Chat never
 * constructs or replaces any of them (enforced by ArchitectureBoundaryTest).
 */
interface ChatExecutionPort {
    val settingsRepository: SettingsRepository
    val keySession: KeySession
    val recoveredAckStore: RecoveredAckStore
    val reviewHistory: ReviewHistory
    val connectionRegistry: ConnectionRegistry
    val executionStore: ExecutionStore
    val executionEventAdapter: ExecutionEventAdapter
    val executionController: ExecutionController
    val runLeases: RunLeaseRegistry
    val backgroundRunStopRequests: SharedFlow<String>
    var debugSessionListStallMs: Long

    suspend fun replayConfirmedAfterAck(instanceKey: String, runId: String)
}

/** Full port implemented by the APP composition root for the Chat feature. */
interface ChatRuntimePort : ChatHostPort, ChatEnginePort, ChatExecutionPort

package com.crush.mobile.feature.code

import com.crush.mobile.core.binding.EngineBinding
import com.crush.mobile.data.project.ProjectTrustService
import com.crush.mobile.data.project.RoomProjectStore
import com.crush.mobile.domain.file.ReviewHistory
import com.crush.mobile.project.ProjectRef
import java.util.UUID
import kotlinx.coroutines.flow.StateFlow

/**
 * CODE -> CORE/APP inversion seam.
 *
 * The Code feature (project registry/trust/binding entry points and the
 * Review surface) never imports the composition root or the application class.
 * The APP shell injects an implementation of this feature-owned port. The
 * composition root remains the sole owner of engine runtimes, leases, trust
 * state and review history; Code observes and requests transitions through
 * this narrow API.
 */
interface CodeRuntimePort {
    /** The binding currently driving the Code/Chat surface split. */
    val activeBinding: StateFlow<EngineBinding>

    /** Non-null while a requested binding change waits on an unresolved cancel. */
    val bindingBlockedReason: StateFlow<String?>

    /** Central pre-bind crushrc consent gate and recorder. */
    val projectTrust: ProjectTrustService

    /** Durable project registry; the host resolves the store for the ViewModel. */
    val projectStore: RoomProjectStore

    /** Process-scoped review history read/reverted by the Review surface. */
    val reviewHistory: ReviewHistory

    /** Stable project id -> engine instance key derivation. */
    fun instanceKeyFor(id: UUID): String

    /** True while this engine instance owns an in-flight run. */
    fun isRunInFlight(instanceKey: String): Boolean

    /** True while a cancellation on this instance is still unresolved. */
    fun hasUnresolvedCancellation(instanceKey: String): Boolean

    /** Stops and forgets a project's engine runtime, refusing while it is busy. */
    fun forgetProjectEngine(id: UUID): Boolean

    /** Bind the project (or null for the legacy workspace) through the central guard. */
    fun setActiveProject(ref: ProjectRef?): Boolean

    /** Consume a pending restored-project trust prompt. */
    fun clearPendingProjectTrust()
}

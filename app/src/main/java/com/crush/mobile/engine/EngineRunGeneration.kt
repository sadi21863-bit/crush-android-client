package com.crush.mobile.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Stable identity of ONE engine instance for the life of the process.
 *
 * The value is the same `instanceKey` every other engine-owned resource is
 * already keyed by: "" for the legacy process-single engine, "chat" for the
 * chat pool, and "p<uuid8>" for a project child. Keeping the identity in the
 * generation token is what makes two engines with the SAME numeric run count
 * non-interchangeable: an id minted by A must never be accepted by B just
 * because both happen to be on run 1.
 */
@JvmInline
value class EngineInstanceId(val value: String) {

    val isLegacy: Boolean get() = value.isEmpty()

    /** Log/report label; the legacy instance has no key to print. */
    val label: String get() = if (isLegacy) "legacy" else value

    companion object {
        val LEGACY = EngineInstanceId("")
    }
}

/**
 * An immutable `(engine instance, run)` pair.
 *
 * A Crush workspace id is minted by ONE engine PROCESS, so it is only valid
 * for the exact [run] of the exact [instance] that created it. Equality is
 * deliberately full-token: two runs with the same [run] number on different
 * instances are different generations.
 */
data class EngineGeneration(
    val instance: EngineInstanceId,
    val run: Long,
)

/**
 * The run clock of ONE engine instance / project-engine lifecycle.
 *
 * OWNERSHIP: exactly one [EngineRunGeneration] exists per [EngineInstanceId]
 * per process, and the instance's [EngineSupervisor] calls [beginRun] once
 * per successful new engine run. A restart of engine A therefore moves ONLY
 * A's clock; B's clock is a different object and cannot observe A's bump.
 *
 * This is deliberately NOT a single process-global counter. The previous
 * design had one `AtomicLong` shared by every manager, so restarting project
 * A made project B flush a perfectly live workspace id and invalidated B's
 * execution evidence. Scoping the clock to the engine identity is the fix.
 *
 * The clock is monotonic per instance and continues across supervisor
 * objects: if a key's runtime is stopped and started again, the next
 * successful run gets a HIGHER number than any id previously minted for that
 * key, so stale ids from before the stop stay dead.
 */
class EngineRunGeneration internal constructor(val instance: EngineInstanceId) {

    private val run = AtomicLong(0L)

    /** The engine run currently serving, or run 0 before the first start. */
    fun current(): EngineGeneration = EngineGeneration(instance, run.get())

    /**
     * Marks the beginning of a NEW engine process for this instance.
     *
     * Called by the owning supervisor immediately BEFORE it publishes
     * `EngineState.Running`, so any collector woken by that state already
     * reads the new generation and cannot mint a workspace against the old
     * one.
     */
    internal fun beginRun(): EngineGeneration = EngineGeneration(instance, run.incrementAndGet())

    /** Pure trust check: a token is accepted only for this exact run. */
    fun isCurrent(token: EngineGeneration?): Boolean =
        token != null && token == current()

    override fun toString(): String = "EngineRunGeneration(${instance.label})"
}

/**
 * Process-lifecycle owner for the one clock per engine identity.
 *
 * WHY A LOOKUP AT ALL: the supervisor owns the authoritative clock, but a
 * `WorkspaceManager` is constructed OUTSIDE the DI graph (once per
 * ChatViewModel bootstrap) and only receives a `CrushApi`. The API's UDS path
 * carries the instance key, so a default manager can find the same clock the
 * supervisor uses without a new constructor requirement at call sites this
 * change does not own.
 *
 * THIS IS NOT THE OLD GLOBAL COUNTER: entries are independent objects keyed
 * by the existing engine identity, no operation mutates more than one entry,
 * and no consumer can read another instance's value. Entries are never
 * evicted because the engine identity itself lives for the process (the
 * container's registry is also never-evict and one supervisor per key is the
 * established invariant).
 */
internal object EngineRunGenerations {

    private val byInstance = ConcurrentHashMap<EngineInstanceId, EngineRunGeneration>()

    fun forInstance(instance: EngineInstanceId): EngineRunGeneration =
        byInstance.computeIfAbsent(instance) { EngineRunGeneration(it) }

    fun currentFor(instance: EngineInstanceId): EngineGeneration =
        forInstance(instance).current()
}

package com.crush.mobile.execution

/**
 * Pure rules for invalidating deferred confirmed evidence.
 *
 * A confirmed event buffered in memory may be the ONLY surviving copy after a
 * database outage. It may be cleared ONLY when the invalidation was durably
 * committed; a failed or zero-row write must preserve it for a later retry.
 */
object EvidenceInvalidation {

    fun reason(outcome: ConfirmedApply): String = when (outcome) {
        ConfirmedApply.Stale -> "recovery:replay_stale"
        ConfirmedApply.Conflict -> "recovery:replay_conflict"
        ConfirmedApply.IntegrityFailure -> "recovery:replay_integrity_failure"
        is ConfirmedApply.Unavailable -> "recovery:replay_unavailable"
        else -> "recovery:replay_unproven"
    }

    fun shouldClearEvidence(durableCommit: Boolean): Boolean = durableCommit
}

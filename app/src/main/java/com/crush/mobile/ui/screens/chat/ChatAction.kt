package com.crush.mobile.ui.screens.chat

/**
 * Phase 2a (V2 plan §5.4): every Chat interaction that crosses the
 * content/host seam.
 *
 * Content-local state (sheet visibility, the session and model sheets)
 * deliberately does not appear here; it stays `remember`-scoped in the
 * content layer. Permission decisions carry a request id because the engine
 * can replace the pending request between the tap and the dispatch.
 */
sealed interface ChatAction {

    data class DraftChanged(val text: String) : ChatAction
    data object Send : ChatAction
    data object Stop : ChatAction

    data object NewChat : ChatAction
    /**
     * Contextual engine start (V2-16): shown on the list whenever the bound
     * instance has no confirmed live engine. ViewModel-owned - it must reach
     * [ChatViewModel.startEngine], never become a host navigation effect.
     */
    data object StartEngine : ChatAction
    data object OpenSessions : ChatAction
    data object OpenModels : ChatAction
    data object OpenReview : ChatAction
    /** Opens Diagnostics, where recovered-run details live. */
    data object OpenDiagnostics : ChatAction

    data class SelectModel(val id: String) : ChatAction
    data object ReloadModels : ChatAction

    data class SelectSession(val id: String) : ChatAction
    data class DeleteSession(val id: String) : ChatAction

    data class AllowOnce(val requestId: String) : ChatAction
    data class AllowForSession(val requestId: String) : ChatAction
    data class DenyPermission(val requestId: String) : ChatAction

    data object ReleaseQuestion : ChatAction
    /** A12: answers for every prompt in the open batch. */
    data class SubmitQuestion(val answers: List<AskAnswerDraft>) : ChatAction

    data class Retry(val text: String) : ChatAction
}

/** Navigation targets the host owns; the Chat ViewModel never navigates. */
enum class HostDestination { Review, Diagnostics }

/**
 * An explicit host continuation.
 *
 * `dispatch` never returns `Unit`: every action either mutates ViewModel state
 * (explicit [None]) or asks the host to do something it alone can do.
 */
sealed interface ChatHostEffect {
    data object None : ChatHostEffect
    data class Navigate(val destination: HostDestination) : ChatHostEffect
}

package com.crush.mobile.ui.screens.chat

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.crush.mobile.CrushMobileApp
import com.crush.mobile.di.AppContainer
import com.crush.mobile.util.AppLog

/**
 * The Chat HOST (V2 plan §5.6).
 *
 * This function owns everything the content layer may not: the Context, the
 * container, the ViewModel, navigation, and the engine's lifecycle effects. It
 * hands the content one immutable [ChatViewState] and one action sink.
 *
 * The host body is otherwise preserved from the pre-2b.1 screen: the same
 * LaunchedEffects, in the same order, with the same comments. Only the subtree
 * below the Scaffold moved into [ChatContent].
 */
@Composable
fun ChatScreen(
    onOpenReview: () -> Unit,
    onOpenDiagnostics: () -> Unit = {},
    isLocked: Boolean = false
) {
    val context = LocalContext.current
    val container: AppContainer = (context.applicationContext as CrushMobileApp).container
    // D7 (execution ownership): the controller is container-scoped PER ENGINE
    // INSTANCE. The screen is only a view over it, so leaving this destination
    // (Settings, Projects, a deep link, activity recreation) never clears the
    // controller and never cancels an active run's coroutine.
    val activeInstanceKey by container.activeInstanceKey.collectAsStateWithLifecycle()
    val vm: ChatViewModel = remember(activeInstanceKey) {
        container.chatControllerFor(activeInstanceKey)
    }
    // Phase 2a's coherent snapshot is the ONLY source of renderable state: the
    // binding/key pair and the engine sample are assembled together, so content
    // can never be composed from a new binding with the previous engine's state.
    val host by vm.hostState.collectAsStateWithLifecycle()
    // The engine state of WHATEVER instance the chat layer is bound to ("" =
    // legacy engine on the process-single supervisor; "p<uuid8>" = a project's
    // own engine child). The container flips this flow when the Projects
    // surface opens a project.
    val engineState by container.engineStateForActiveInstance.collectAsStateWithLifecycle()
    val keyAvailable by container.keyAvailable.collectAsStateWithLifecycle()

    // Tell the ViewModel the gate is closed. It cannot infer this: the lock state
    // lives in MainActivity, and composing this screen behind an overlay was
    // exactly how the engine booted and the key decrypted while locked.
    LaunchedEffect(vm, isLocked) { vm.onLockStateChanged(isLocked) }

    // Prewarm is read from the coherent host snapshot - the SAME TuningPolicy
    // result AppContainer.applyTuning pushes into the supervisor. A separate
    // collectAsStateWithLifecycle(initialValue = AppSettings()) resolved AUTO
    // on the first frame and started the engine even when the persisted value
    // was Off (flow 23). The host seed is non-ready with prewarm=false, and the
    // combine waits for the persisted settings flow.
    val prewarm = host.inputs.prewarmAtComposition

    // The engine was never started on this path: only ChatViewModel touched the
    // supervisor for setWorkActive, so the chat screen sat on "engine stopped"
    // forever. Start it here, and deliberately do NOT stop it on dispose so
    // navigating away cannot invalidate an in-flight session.
    //
    // This now honours the prewarm setting, which this screen used to write and
    // then ignore - the row was a dead control for as long as it existed. With
    // prewarm OFF the boot is deferred to the first keystroke (see the composer's
    // onChange below) instead of happening at composition.
    //
    // The deferral is NOT free and the cost is deliberate. Nothing else in the
    // app calls start(), and send() returns silently while the port is still
    // null, so a cold engine cannot be recovered from by the send path itself -
    // which means the composer has to stay typeable or the screen is simply
    // dead with no way out. The price is a first message that waits for the
    // ~3s boot instead of meeting a warm engine, paid for ~59MB of RAM not being
    // held on a device that may never chat. This must NOT be "simplified" back
    // into an unconditional start().
    // START the ACTIVE engine instance when composing (prewarm on), and again
    // every time the ACTIVE INSTANCE changes (ADR-0001 slice 2, 2026-11-03).
    // bindProject alone cannot start the new instance's engine, and nothing
    // else in the app calls start() except the composer's first keystroke -
    // without this the project chat sat on "engine stopped" with no way out
    // (measured 21:39 on device, test-project). With prewarm OFF the boot
    // defers to the first keystroke instead, which targets the bound instance
    // too (vm.startEngine()).
    LaunchedEffect(vm, activeInstanceKey, host.inputs.snapshotReady, prewarm) {
        vm.bindProject()
        // The seed carries prewarm=false and snapshotReady=false. Returning here
        // is what keeps a persisted Off from being overwritten by AUTO on the
        // first frame; the effect re-runs when the real settings land.
        if (!host.inputs.snapshotReady) return@LaunchedEffect
        if (prewarm) {
            AppLog.i("Chat", "starting supervisor for instance '$activeInstanceKey' (prewarm on)")
            vm.startEngine()
        } else {
            AppLog.i("Chat", "prewarm off; supervisor deferred to first input for $activeInstanceKey")
        }
        // Returning to a controller whose engine kept running may find its
        // deferred reader stopped by the switch-away revocation; restart it
        // without touching any run or lease.
        vm.ensureEventStreamAttached()
    }

    LaunchedEffect(vm, engineState) { vm.bindEngine(engineState) }    // Provider is chosen on the Settings screen, which has its own ViewModel.
    LaunchedEffect(vm) { vm.observeProviderChanges() }
    LaunchedEffect(vm) { vm.observeReasoningDisplay() }
    // An unlock is the only event that can make a blocked bootstrap retryable;
    // engine state does not change when the user authenticates.
    LaunchedEffect(vm, keyAvailable) { vm.onKeyAvailable() }

    // The content projection is built once per coherent host snapshot.
    val view = remember(host) { host.chat.toViewState(host.inputs) }

    // V2-5 IA: the Chat/Code routes are list-first. The same projected state
    // and action seam serve the list; a conversation is one selection away.
    // D7: keyed to the instance so a return to an already-open conversation
    // (Settings detour, activity recreation) keeps the conversation instead of
    // resetting to the list; a live run on this instance always opens on the
    // running conversation, never behind the session list.
    var showList by rememberSaveable(activeInstanceKey) {
        mutableStateOf(!container.runLeases.peek(activeInstanceKey).holdsEngine)
    }
    LaunchedEffect(showList, vm, view.run.engineReady, activeInstanceKey) {
        if (showList && view.run.engineReady) {
            vm.dispatch(ChatAction.OpenSessions)
        }
    }
    // Back from a conversation returns to the list (the route itself is a
    // primary destination, so there is no nav entry to pop). While a turn is
    // streaming, leave Back alone rather than hiding a prompt behind it.
    BackHandler(enabled = !showList && !view.run.streaming) { showList = true }

    // §5.4.2: the composer's onChange crosses the seam as DraftChanged, and the
    // host's wrapper applies the gate. `rememberDraftCallback` reads canType and
    // prewarm through rememberUpdatedState, so the lambda content captured in an
    // earlier composition still decides with the CURRENT snapshot - never with
    // the composition-time values. T2B1-04 pins all four freshness rows.
    val onDraft = rememberDraftCallback(
        canType = view.composer.canType,
        prewarm = host.inputs.prewarm,
        startEngine = vm::startEngine,
        send = { action -> vm.dispatch(action) },
    )

    val onAction: (ChatAction) -> Unit = { action ->
        if (action is ChatAction.SelectSession || action is ChatAction.NewChat) {
            showList = false
        }
        if (action is ChatAction.DraftChanged) {
            onDraft(action.text)
        } else {
            when (val effect = vm.dispatch(action)) {
                ChatHostEffect.None -> Unit
                is ChatHostEffect.Navigate -> when (effect.destination) {
                    HostDestination.Review -> onOpenReview()
                    HostDestination.Diagnostics -> onOpenDiagnostics()
                }
            }
        }
    }

    if (showList) {
        ChatListContent(state = view, onAction = onAction)
    } else {
        ChatContent(
            state = view,
            onAction = onAction,
        )
    }
}

/**
 * §5.4.2 + Appendix C.2: the host's draft-callback wrapper.
 *
 * The lambda is remembered ONCE, so content keeps a stable callback across
 * recompositions; every decision it makes reads the latest values through
 * `rememberUpdatedState`. A captured composition snapshot is never consulted.
 */
@Composable
internal fun rememberDraftCallback(
    canType: Boolean,
    prewarm: Boolean,
    startEngine: () -> Unit,
    send: (ChatAction) -> Unit,
): (String) -> Unit {
    val canTypeState = rememberUpdatedState(canType)
    val prewarmState = rememberUpdatedState(prewarm)
    val startEngineState = rememberUpdatedState(startEngine)
    val sendState = rememberUpdatedState(send)

    return remember<(String) -> Unit> {
        { text: String ->
            ChatDispatch.draft(
                text = text,
                canType = canTypeState.value,
                prewarm = prewarmState.value,
                startEngine = { startEngineState.value() },
                send = { action -> sendState.value(action) },
            )
        }
    }
}


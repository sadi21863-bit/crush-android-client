package com.crush.mobile

import com.crush.mobile.core.binding.EngineBinding

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.compose.rememberNavController
import com.crush.mobile.engine.EngineCompatibility
import com.crush.mobile.ui.components.CrushrcTrustDialog
import com.crush.mobile.ui.components.crushrcTrustNote
import com.crush.mobile.ui.navigation.CrushShell
import com.crush.mobile.ui.navigation.NavGraph
import com.crush.mobile.ui.navigation.Screen
import com.crush.mobile.ui.screens.lock.LockOverlay
import com.crush.mobile.ui.AppLockPolicy
import com.crush.mobile.ui.StartRoute
import com.crush.mobile.ui.theme.CrushMobileTheme
import com.crush.mobile.data.local.SecureKeyStore
import com.crush.mobile.data.local.DeviceCredentialPrompt
import com.crush.mobile.util.AppLog
import java.io.File
import kotlinx.coroutines.launch

/**
 * Terminal screen for a device that cannot run the bundled engine.
 *
 * WHY A WHOLE SCREEN and not a banner: there is nothing left to show. The
 * engine IS the app - without it there is no chat, no model picker, and no
 * setting that changes anything. Rendering navigation anyway would be the
 * "engine failed" experience in disguise: a UI that looks alive and is not.
 *
 * The copy is [EngineCompatibility.Result.Unsupported.reason], which is written
 * for a person rather than an engineer - it names the actual cause (a 32-bit
 * CPU) and says what would work instead.
 */
@Composable
private fun EngineUnsupportedScreen(
    reason: String,
    onRetry: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "This phone can't run Crush Mobile",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = reason,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(32.dp))
        Button(onClick = onRetry) {
            Text("Check again")
        }
    }
}

/**
 * Hosts the app and owns the lock gate.
 *
 * The gate is an overlay, not a route, so backgrounding and unlocking the app
 * does not reset the navigation stack or discard a half-typed message.
 *
 * [onPause] records a monotonic timestamp and [onResume] hands the elapsed time
 * to [AppLockPolicy]. Wall-clock time is deliberately avoided: an NTP correction
 * or a manual clock change must not be able to fake a short absence and skip the
 * lock.
 */
class MainActivity : androidx.fragment.app.FragmentActivity() {

    private lateinit var credentialLauncher: ActivityResultLauncher<Intent>

    /**
     * V2-16: the notification is the user-perceptible half of the foreground
     * service. Requested once per activity instance, and only while a run is
     * actually active (see [requestNotificationPermissionIfNeeded]).
     */
    private lateinit var notificationPermissionLauncher: ActivityResultLauncher<String>

    /** One ask per instance, so a denial does not produce a prompt loop. */
    private var notificationPermissionRequested = false

    private var coldStart = true

    /**
     * The DI container, resolved once. The lock's temporal state lives in the
     * container ([LockState]), NOT in instance fields: Android recreated this
     * activity around a credential-screen closure THREE SECONDS after a
     * successful unlock, and every instance field reset - the recreated
     * instance re-prompted a user it had just verified (the double-prompt bug,
     * device logs 14:23:26.846 OPEN -> 14:23:29.307 PROMPT with a fresh
     * coldStart). Pause/unlock stamps must outlive the recreating activity the
     * same way [com.crush.mobile.di.AppContainer.keySession] does.
     */
    private val container: com.crush.mobile.di.AppContainer by lazy {
        (application as com.crush.mobile.CrushMobileApp).container
    }

    /**
     * One store for the whole Activity. `needsUnlock` is instance state, so a
     * per-recomposition instance reported whatever that instance last did rather
     * than what actually happened.
     */
    private val store: SecureKeyStore by lazy { SecureKeyStore(this) }

    private val gateState = mutableStateOf(AppLockPolicy.Gate.OPEN)

    /**
     * Human-facing reason the bundled engine cannot run here, or null when it can.
     *
     * Held as state rather than a local so "Check again" can flip it: the ABI is
     * fixed, but `hasBundledEngine` is not - the native library is extracted at
     * install and its presence is the one input a retry could genuinely change.
     *
     * Evaluated in onCreate, never in composition. The inputs are one
     * File.exists() and a constant array from Build, so recomputing per frame
     * would be I/O for a value that cannot vary between frames.
     */
    private var engineUnsupportedReason by mutableStateOf<String?>(null)

    /**
     * Asks [EngineCompatibility] whether the engine can run at all.
     *
     * The alternative - letting the user into chat and reporting the failure
     * there - is the worst available outcome: the app opens, looks completely
     * normal, and "engine failed" means nothing to someone who does not know an
     * engine exists. Refusing to pretend is the whole point of this check.
     */
    private fun checkEngineCompatibility() {
        // Checked against the app's nativeLibraryDir, which is where AGP extracts
        // the engine when useLegacyPackaging is on. Typed against android.content.Context
        // explicitly because the implicit applicationContext is a platform Context.
        // Read the location from applicationInfo, not from Context.nativeLibraryDir.
        // EnginePaths already resolves the engine this way (EnginePaths.kt:36), and
        // matching it means this check cannot disagree with the code that will
        // actually try to exec the binary.
        val hasBundledEngine =
            File(applicationInfo.nativeLibraryDir, ENGINE_BINARY).exists()
        val reason =
            (EngineCompatibility.evaluateDevice(hasBundledEngine)
                as? EngineCompatibility.Result.Unsupported)?.reason
        engineUnsupportedReason = reason
        if (reason != null) {
            AppLog.w("Main", "engine cannot run: $reason")
        } else {
            AppLog.i("Main", "engine compatible (bundled=$hasBundledEngine)")
        }
    }

    /**
     * V2-16: ask for POST_NOTIFICATIONS the first time a run becomes active
     * while this activity is RESUMED. Below API 33 the permission does not
     * exist, so this is a no-op. Denial is honoured: the foreground service
     * still runs (and remains visible in the Task Manager), it just has no
     * notification-drawer entry - the documented denial UX from the V2-16
     * feasibility report (F6).
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (notificationPermissionRequested) return
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        notificationPermissionRequested = true
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.i("Main", "onCreate")

        val container = (application as CrushMobileApp).container

        // O11 harness: only a debuggable build can arm the session-list stall,
        // and only from an explicit launch extra. Release builds have the
        // FLAG_DEBUGGABLE bit clear, so this is 0 and the delay is never taken.
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            container.debugSessionListStallMs = com.crush.mobile.util.DebugStall.sessionsMs(
                debuggable = true,
                extraMs = intent?.getLongExtra(
                    com.crush.mobile.util.DebugStall.SESSIONS_EXTRA,
                    0L,
                ) ?: 0L,
            )
        }

        // Routes the system PIN/pattern/password screen result back to the
        // pending unlock. Registered here because the credential screen is an
        // Activity, not a dialog, so it cannot report through a callback.
        credentialLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            DeviceCredentialPrompt.deliverResult(result.resultCode)
        }
        DeviceCredentialPrompt.register(this, credentialLauncher)

        // V2-16: the notification-permission launcher follows the credential
        // launcher pattern and is registered before any run can become active.
        notificationPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            AppLog.i("Main", "POST_NOTIFICATIONS granted=$granted")
            // API 33+ (measured 2026-12-08): the service's startForeground()
            // can beat this prompt, and Android 13 does not post the dropped
            // notification when the user later allows it - the first run after
            // a fresh install would stay notification-less until the next run.
            // Re-publishing the current state fixes that without touching the
            // run. Denial is honoured: nothing is retried.
            if (granted) {
                runCatching { container.backgroundRuns.onNotificationPermissionGranted() }
                    .onFailure { AppLog.w("Main", "notification refresh failed", it) }
            }
        }

        // The keeper is process-scoped in the container; start() is idempotent,
        // so an activity recreation only re-arms the same collector.
        container.backgroundRuns.start()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                container.runInFlight.collect { active ->
                    if (active.isNotEmpty()) requestNotificationPermissionIfNeeded()
                }
            }
        }

        // Before setContent, so the very first frame is already the decision
        // rather than a frame of chat that has to be taken back.
        checkEngineCompatibility()

        setContent {
            // Nullable initial ON PURPOSE. `AppSettings()` names the RESOLVER
            // default provider, while the persisted id may be a different one
            // (the owner runs `opencode-go`); deciding the launch route against
            // that placeholder is the same mirror-vs-persisted race that
            // produced "no API key" for an intact key (2026-10-20). Wait for the
            // first PERSISTED snapshot instead.
            val settingsOrNull by container.settingsRepository.settings.collectAsState(
                initial = null
            )

            CrushMobileTheme(themeMode = settingsOrNull?.themeMode ?: "system") {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val settings = settingsOrNull
                    if (settings == null) {
                        // A DataStore read, usually a frame or two. Rendering a
                        // route before it lands would decide - and PIN - the
                        // wrong start destination.
                        return@Surface
                    }

                    // One store instance for the whole Activity.
                    val store = this.store
                    val navController = rememberNavController()

                    // Finding 12 (2026-11-18): the start destination is a LAUNCH
                    // decision, pinned for the process by LaunchRouteState. It
                    // used to be derived from `settings.providerId`, so selecting
                    // a provider with no stored key in Settings rebuilt the
                    // NavHost and discarded the Settings stack. A settings write
                    // may change the NEXT launch; it may not re-route this one.
                    val startWithChat = container.launchRoute.startWithChat {
                        val has = store.hasStoredCiphertext(settings.providerId)
                        // 2026-12-09 (API 35 device): a cold start once landed on
                        // Onboarding while provider_id=opencode-go and ct.opencode-go
                        // both existed. This line is the only way to tell a route
                        // decision from a restored back stack, so it logs the exact
                        // inputs ONCE per process (the probe is memoised).
                        com.crush.mobile.util.AppLog.i(
                            "Main",
                            "launch route probe: provider=${settings.providerId} hasCt=$has"
                        )
                        has
                    }
                    com.crush.mobile.util.AppLog.i(
                        "Main",
                        "launch route: startWithChat=$startWithChat"
                    )
                    val startDestination =
                        if (startWithChat) Screen.Chat.route else Screen.Onboarding.route

                    Box(Modifier.fillMaxSize()) {
                        // NavGraph is the ONLY thing that reaches ChatScreen,
                        // and ChatScreen is the only thing that calls
                        // engineSupervisor.start(). Not composing it here is what
                        // actually prevents the chat flow from starting - not
                        // just hiding it behind an error.
                        val unsupported = engineUnsupportedReason
                        if (unsupported != null) {
                            EngineUnsupportedScreen(
                                reason = unsupported,
                                onRetry = { checkEngineCompatibility() }
                            )
                        } else {
                // The Chat/Code tabs are distinct even though both use the
                // chat route: a project-bound chat is Crush Code, a legacy
                // chat is Crush Chat. Tapping Crush Chat resets the binding.
                val activeBinding by container.activeBinding.collectAsState()
                CrushShell(
                    navController = navController,
                    fallbackRoute = startDestination,
                    codeActive = activeBinding is EngineBinding.Project,
                    onSelectChat = {
                        // D7 (2026-12-16): an active project run belongs to the
                        // container-owned controller and its engine stays alive
                        // while in flight, so switching to Crush Chat must not
                        // be vetoed. Only an unresolved cancellation refuses the
                        // switch (applyBinding fails closed with the reason).
                        if (container.setActiveProject(null)) {
                            true
                        } else {
                            // P2 (2026-12-13): the bind is deferred while a
                            // cancellation is unresolved. Do not navigate onto
                            // the old binding.
                            Toast.makeText(
                                this@MainActivity,
                                container.bindingBlockedReason.value
                                    ?: "Another run is still stopping. Try again in a moment.",
                                Toast.LENGTH_SHORT,
                            ).show()
                            false
                        }
                    },
                ) {
                                NavGraph(
                                    navController = navController,
                                    startDestination = startDestination,
                                    // The chat tree must know the gate is closed, not
                                    // just render behind the overlay.
                                    isLocked = gateState.value == AppLockPolicy.Gate.PROMPT,
                                    // APP composition root supplies the feature-owned
                                    // ports; features never import AppContainer.
                                    chatPort = container,
                                    codePort = container,
                                )
                            }
                        }
                        // Deliberately OUTSIDE the branch above. The lock gate is
                        // not a compatibility concern: a locked app must not
                        // start acting because the platform check happened to
                        // fail. The overlay is shown over the compatibility
                        // message, and unlocking simply reveals it again.
                        if (gateState.value == AppLockPolicy.Gate.PROMPT) {
                            LockOverlay(
                                store = store,
                                keySession = container.keySession,
                                providerId = settings.providerId,
                                onUnlocked = {
                                    // The gate IS the unlocked flag. An earlier
                                    // version kept a separate latched boolean that
                                    // stayed true after the first unlock, so the
                                    // app never locked again.
                                    gateState.value = AppLockPolicy.Gate.OPEN
                                    // The unlock path never goes through
                                    // onPause/onResume (the activity stayed
                                    // resumed under the overlay), so the flag
                                    // backgrounding set must be dropped here -
                                    // otherwise every user screenshot stays
                                    // black for the rest of the session.
                                    window.clearFlags(
                                        WindowManager.LayoutParams.FLAG_SECURE
                                    )
                                    // Stamp presence in the PROCESS-scoped lock
                                    // state so the imminent onResume honours the
                                    // fresh auth, and so an activity recreation
                                    // (which resets all instance fields but not
                                    // the process) cannot forget it.
                                    container.lockState.noteUnlock()
                                    // Let the chat layer retry now that a key is
                                    // actually in hand.
                                    container.notifyKeyAvailable()
                                }
                            )
                        }
                        // S-02 (2026-11-05): the root-level host for a BLOCKED
                        // last-binding restore. LockOverlay's hosting pattern
                        // exactly - a process-scoped container state flow
                        // rendered as an app-root dialog rather than a route,
                        // because the prompt must surface over WHATEVER screen
                        // a cold boot landed on and must never be lost to a
                        // back-stack entry's lifetime. Rendered ONLY behind an
                        // OPEN lock gate: an app that owes the user a
                        // credential prompt must not also offer "run this
                        // bash" above its own lock surface; the pending flow
                        // is not one-shot (nothing is consumed by waiting), so
                        // the request SURVIVES the locked window and renders
                        // at unlock. Approve = the container's
                        // approvePendingProjectTrust (consent recorded for the
                        // current bytes, then the exact binding the restore
                        // had wanted); Cancel keeps the legacy default bound -
                        // the folder stays openable through the Projects gate
                        // only.
                        if (gateState.value == AppLockPolicy.Gate.OPEN) {
                            val pendingTrust by container.pendingProjectTrust.collectAsState()
                            pendingTrust?.let { pending ->
                                CrushrcTrustDialog(
                                    folderLabel = pending.ref.label,
                                    reasonNote = crushrcTrustNote(pending.kind),
                                    onConfirm = { container.approvePendingProjectTrust() },
                                    onDismiss = { container.clearPendingProjectTrust() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        // FLAG_SECURE BEFORE the platform picture is taken (2026-10-27). The
        // task-switcher and screen-capture snapshot of this activity used to
        // show whatever was on screen, so backgrounding the app put unlocked
        // chat history into the OS screenshots bucket at
        // /data/system_de/0/recent_images - outside app-private storage and
        // readable with shell access. Setting the flag first means the
        // system must render the task's update as black.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        super.onPause()
        container.lockState.notePause()
    }

    override fun onResume() {
        super.onResume()
        val lock = container.lockState
        val keySession = container.keySession
        // ANY stored credential, not just the selected provider's. A key for a
        // provider the user is not currently using is still a secret at rest, so
        // it must still sit behind the gate. Scoping this to one provider would
        // leave an at-rest credential after a provider switch unguarded.
        //
        // The unlock flow tolerates the selected provider having no key, so this
        // cannot trap the user in the overlay; see LockOverlay.
        val hasCiphertext = store.providersWithKeys().isNotEmpty()
        // Captured BEFORE the reset below. Logging after it meant every line read
        // "coldStart=false", so the log could not distinguish a cold launch from
        // a resume - which is precisely the distinction being debugged.
        val wasColdStart = coldStart
        // Everything the gate decides on comes from the PROCESS-scoped lock
        // state: the real absence, suppressed to 0 when the unlock happened
        // within the current absence window (a fresh unlock restarts the trust
        // age; see LockState.trustAgeSeconds), and the verification flag. The
        // gate deliberately does NOT read keySession.isUnlocked here: the
        // overlay's auth success can legitimately complete WITHOUT a cached key
        // (blank read for a provider with no ciphertext; keySession also has
        // independent writers/clearers), and deciding on the cache is what made
        // a successful auth evaporate into a second prompt.
        val freshUnlock = lock.isFreshUnlock()
        val agedOut = lock.ageIfAbsent(LOCK_GRACE_SEC)
        val trustAge = lock.trustAgeSeconds()
        if (agedOut) {
            keySession.clear()
        }
        // isColdStart stays false UNCONDITIONALLY: a fresh process has no
        // ownerVerified, which decide() answers PROMPT through the
        // existing alreadyUnlocked branch - there is no scenario where the
        // first resume of an activity instance needs a rule of its own beyond
        // that (a recreated instance belongs to a process where the user may
        // have JUST authenticated, and prompting then is the bug).
        val gate = AppLockPolicy.decide(
            hasCiphertext = hasCiphertext,
            alreadyUnlocked = lock.ownerVerified,
            isColdStart = false,
            secondsSinceBackground = trustAge,
            graceSeconds = LOCK_GRACE_SEC
        )
        coldStart = false
        // Dropping the in-memory key on lock is the whole point of the gate.
        if (gate == AppLockPolicy.Gate.PROMPT) keySession.clear()
        gateState.value = gate
        // Screenshots of unlocked chat are protected by the flag set in
        // onPause; the gate decision decides whether they stay protected while
        // the app is FOREGROUND too. Cleared only after the gate check has
        // passed, so a locked resume never shows - or photographs - unlocked
        // content behind the overlay.
        if (gate == AppLockPolicy.Gate.OPEN) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        }
        AppLog.i(
            "Main",
            "resume gate=$gate coldStart=$wasColdStart away=${trustAge ?: -1}s " +
                "ciphertext=$hasCiphertext wasUnlocked=${keySession.isUnlocked} " +
                "verified=${lock.ownerVerified} freshUnlock=$freshUnlock"
        )
    }

    private companion object {
        /**
         * File name of the bundled engine as it appears in nativeLibraryDir.
         *
         * Duplicated from EnginePaths on purpose: that class's constructor
         * mkdir()s four directories, and the question being asked here is a
         * yes/no one that must not have side effects. Kept in sync by the
         * single jniLibs/abi decision documented on
         * [EngineCompatibility.BUNDLED_ABI].
         */
        const val ENGINE_BINARY = "libcrush.so"

        /**
         * How long the in-memory key survives backgrounding.
         *
         * WAS described as matching a Keystore auth window. It does not, and
         * cannot: there is no auth window any more. `SecureKeyStore` no longer
         * gates its key on authentication - removing that gate fixed an API 30+
         * onboarding crash - so `read()` always succeeds and a keystore read proves
         * nothing about whether the user is present.
         *
         * So this is purely a UX trade: a brief glance away and back should not
         * cost a biometric prompt. It provides NO protection for the key at rest,
         * which is decryptable whether or not this timer has lapsed.
         *
         * Set to 0 for strict prompt-on-every-resume.
         */
        const val LOCK_GRACE_SEC = 300L
    }
}
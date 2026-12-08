package com.crush.mobile.ui.screens.diagnostics

import android.content.Context
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import com.crush.mobile.CrushMobileApp
import com.crush.mobile.engine.EngineSockets
import com.crush.mobile.engine.EngineState
import com.crush.mobile.ui.screens.chat.displayLine
import com.crush.mobile.ui.screens.chat.toRecoveredOutcomes
import com.crush.mobile.util.AppLog
import com.crush.mobile.data.crush.runCatchingNonCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The single thing a friend can copy and send us when the app misbehaves.
 *
 * Deliberately a plain data class with no Compose types and no Context in its
 * fields. The formatter ([buildReport]) is a pure function of this plus a
 * timestamp, so the exact text that lands on the clipboard can be unit tested
 * without a device, a Keystore or an engine - the same reason StartRoute and
 * normalizeApiKey were extracted as pure functions.
 */
data class DiagnosticsReport(
    val appVersionName: String,
    val versionCode: Long,
    val androidRelease: String,
    val sdkInt: Int,
    val manufacturer: String,
    val model: String,
    val abis: List<String>,
    val engineBinaryPath: String,
    val engineBinaryPresent: Boolean,
    /** e.g. "running (pid 4211, port 39001)" or "stopped". */
    val engineStateLabel: String,
    val enginePort: Int?,
    /**
     * null means "not checked", which is a real outcome: the probe only runs
     * when the supervisor reports a port, and a null must not be rendered as a
     * failure. The supervisor's own KDoc records that HTTP is not authoritative
     * while a stream is live, so this is evidence, never a verdict.
     */
    val engineResponding: Boolean?,
    val engineProbeNote: String?,
    val crash: RecordedCrash?,
    val logPath: String?,
    val logTail: List<String>,
    val logTotalLines: Int,
    /** True when [logTail] was cut down from [logTotalLines] for display. */
    val logTruncatedForDisplay: Boolean,
    /** Anything that could not be collected. Shown so a gap is never silent. */
    val notes: List<String>,
    /**
     * Interrupted runs adopted by startup reconciliation, in the SAME wording
     * the chat uses. Dismissed records are already filtered out; empty is the
     * normal case and is rendered as "none recorded", never as a failure.
     */
    val recoveredRuns: List<RecoveredRunEntry> = emptyList(),

    /**
     * How many records the user dismissed. They are deliberately NOT listed
     * (dismissal means "stop showing me this"), but the report is a developer
     * hand-off: silently omitting them would imply none ever existed. Count
     * only - no ids, no lines.
     */
    val dismissedRecoveredRuns: Int = 0,

    /**
     * V2-16 liveness host, stated honestly. The foreground service only hosts
     * the process/CPU; it never owns a run. A non-null [backgroundStartError]
     * is the last failed start and is kept because a denied start on API 31+
     * is otherwise invisible (the run itself continues).
     */
    val backgroundActive: Int = 0,
    val backgroundServiceRunning: Boolean = false,
    val backgroundStartError: String? = null,
    /**
     * null means "not checked", which is a real outcome: the platform query
     * can fail, and that must not be rendered as "blocked". "allowed" and
     * "blocked" are the only two permission answers.
     */
    val notificationsEnabled: Boolean? = null,
)

/**
 * One recovered record. The id is what a dismissal persists; the line is what
 * every surface shows. Kept together so the UI can dismiss the EXACT rows it
 * rendered rather than re-resolving them from a mutable controller.
 */
data class RecoveredRunEntry(
    val id: String,
    val line: String,
)

/**
 * An uncaught exception recovered from disk.
 *
 * [source] distinguishes the two places it can come from, because they have
 * different lifetimes and that difference is load-bearing - see
 * [DiagnosticsRecorder] for why the archive is the only one that survives a
 * relaunch.
 */
data class RecordedCrash(
    val source: String,
    val capturedAt: String,
    val text: String
)

/**
 * Loads everything the screen shows. Every read happens on [Dispatchers.IO].
 *
 * Nothing here throws. A diagnostics screen that crashes while diagnosing a
 * crash is worse than useless, and the inputs here are exactly the inputs that
 * fail on a friend's phone: a missing file, a half-written file, an engine that
 * is not running, a package manager that refuses.
 */
suspend fun loadDiagnostics(context: Context): DiagnosticsReport =
    withContext(Dispatchers.IO) {
        val notes = mutableListOf<String>()
        val appContext = context.applicationContext

        // ---- version -------------------------------------------------------
        // BuildConfig.VERSION_NAME is NOT used, and cannot be: buildConfig is
        // absent from buildFeatures in app/build.gradle.kts, so no BuildConfig
        // class is generated (confirmed: zero BuildConfig references in the
        // release dex). PackageManager is the source of truth anyway - it is
        // what the launcher and any bug report tool read.
        val pkg = runCatching {
            @Suppress("DEPRECATION")
            appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        }.getOrNull()
        if (pkg == null) notes += "Could not read package info from PackageManager"

        // ---- log -----------------------------------------------------------
        // AppLog.path() is used rather than re-deriving File(filesDir,
        // "app.log"), so a rename inside AppLog cannot silently produce an
        // always-empty screen. It returns the literal "(not initialised)"
        // before init; requiring an absolute path rejects that without having
        // to string-match a sentinel that AppLog is free to change.
        val logFile = runCatching { File(AppLog.path()).takeIf { it.isAbsolute } }
            .getOrNull()
        if (logFile == null) notes += "App log path unavailable (AppLog not initialised)"

        val allLines: List<String> = if (logFile == null) {
            emptyList()
        } else {
            // Tolerates the three states that matter on a fresh install and
            // after a hard kill: absent, present-but-empty (AppLog truncates on
            // every launch), and present with a partial final line (AppLog
            // appends unsynchronised, so a concurrent write can be mid-line).
            runCatching { logFile.readLines() }
                .onFailure { notes += "Could not read app log: ${it.javaClass.simpleName}" }
                .getOrDefault(emptyList())
        }

        // ---- crash ---------------------------------------------------------
        // Two sources, newest first. The archive is authoritative because it
        // is the only one that outlives the process.
        val archived = DiagnosticsRecorder.readArchived(appContext)
        val logged = parseUncaughtFromLog(allLines)
        val crash = when {
            archived != null && logged != null ->
                archived.copy(
                    text = archived.text + "\n\n" +
                        "--- also present in this run's app.log ---\n" + logged.text
                )
            archived != null -> archived
            else -> logged
        }

        // ---- engine --------------------------------------------------------
        val engineFile = File(appContext.applicationInfo.nativeLibraryDir, "libcrush.so")
        val engineBinaryPresent = engineFile.exists()

        // The supervisor is the process-wide SINGLETON on AppContainer, so
        // touching this getter returns the same instance Chat uses rather than
        // making a second polling loop. It is NOT started here: constructing it
        // does not begin supervision, and starting an engine from a diagnostics
        // screen would boot 59MB of Go to answer a question.
        val engineState = runCatching {
            (appContext as? CrushMobileApp)?.container?.engineSupervisor?.state?.value
        }.getOrNull()

        val port = (engineState as? EngineState.Running)?.port
        // Under the Unix-socket transport the engine no longer binds TCP, so
        // `port` is only a sentinel on the Running state. The probe therefore
        // rides the socket file (the sentinel port is displayed untouched; the
        // gate is the state, not the number).
        val responding = if (port != null) probeEngineViaSocket(appContext) else null
        if (port != null && responding == null) {
            notes += "Engine probe did not complete (the socket may be busy, not dead)"
        }

        // ---- background run ------------------------------------------------
        // The SAME keeper the Activity started; `.value` is a plain StateFlow
        // read and never starts the service. Reading it lazily builds the
        // keeper, which is inert until start() is called.
        val backgroundStatus = runCatching {
            (appContext as? CrushMobileApp)?.container?.backgroundRuns?.status?.value
        }.onFailure {
            notes += "Could not read background run status: ${it.javaClass.simpleName}"
        }.getOrNull()
        // A missing container would otherwise render as a healthy "idle".
        if (backgroundStatus == null) {
            notes += "Background run status unavailable (app container not initialised)"
        }

        // null from this call would mean "could not query", which is why the
        // report field is Boolean? - never fold that into "blocked".
        val notificationsEnabled = runCatching {
            NotificationManagerCompat.from(appContext).areNotificationsEnabled()
        }.onFailure {
            notes += "Could not read notification permission: ${it.javaClass.simpleName}"
        }.getOrNull()

        // ---- recovered runs ------------------------------------------------
        // Same controller map the chat renders from, projected with the chat's
        // own labels and filtered by the SAME dismissal set the list uses.
        // Diagnostics must never show a record the list was told to forget.
        val recovered = runCatching {
            val container = (appContext as? CrushMobileApp)?.container
            val dismissed = container?.recoveredAckStore?.acknowledged?.first().orEmpty()
            val all = container?.executionController?.executions?.value.orEmpty()
                .values
                .filter { it.recovered }
                .toRecoveredOutcomes()
                .map { RecoveredRunEntry(it.id, it.displayLine()) }
            val visible = all.filterNot { it.id in dismissed }
            // Pair keeps the count and the visible rows from being resolved
            // against two different snapshots of the controller map.
            visible to (all.size - visible.size)
        }.onFailure {
            notes += "Could not read recovered runs: ${it.javaClass.simpleName}"
        }.getOrDefault(emptyList<RecoveredRunEntry>() to 0)

        DiagnosticsReport(
            appVersionName = pkg?.versionName?.takeIf { it.isNotBlank() } ?: "unknown",
            versionCode = pkg?.let { runCatching { it.longVersionCode }.getOrNull() } ?: -1L,
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER ?: "unknown",
            model = Build.MODEL ?: "unknown",
            abis = Build.SUPPORTED_ABIS.toList(),
            engineBinaryPath = engineFile.absolutePath,
            engineBinaryPresent = engineBinaryPresent,
            engineStateLabel = describeEngineState(engineState),
            enginePort = port,
            engineResponding = responding,
            engineProbeNote = when {
                port == null -> null
                responding == true -> "GET /v1/version returned 200"
                responding == false -> "GET /v1/version did not answer"
                else -> "no response within the timeout"
            },
            crash = crash,
            logPath = logFile?.absolutePath,
            logTail = allLines.takeLast(LOG_LINES_SHOWN),
            logTotalLines = allLines.size,
            logTruncatedForDisplay = allLines.size > LOG_LINES_SHOWN,
            notes = notes,
            recoveredRuns = recovered.first,
            dismissedRecoveredRuns = recovered.second,
            backgroundActive = backgroundStatus?.activeCount ?: 0,
            backgroundServiceRunning = backgroundStatus?.serviceRunning ?: false,
            backgroundStartError = backgroundStatus?.lastStartError,
            notificationsEnabled = notificationsEnabled,
        )
    }

/**
 * Persists a dismissal. Returns false when the write could not be proven, so
 * the screen never removes a row it only hoped was saved.
 */
suspend fun acknowledgeRecoveredRuns(context: Context, ids: Set<String>): Boolean {
    if (ids.isEmpty()) return true
    val store = (context.applicationContext as? CrushMobileApp)
        ?.container
        ?.recoveredAckStore
        ?: return false
    return runCatchingNonCancellation { store.acknowledge(ids) }.isSuccess
}

/**
 * The single text block the user copies.
 *
 * Header first, on purpose: it is the line that makes a WhatsApp message
 * recognisable in a chat full of forwards.
 *
 * [redactSecrets] is applied to the whole block, log included. AppLog is
 * written by hand and never logs the key today, but this text is designed to be
 * pasted into a third-party app, and `files/crush.json` holds the provider key
 * in plaintext by Crush's own design. Anything key-shaped is therefore removed
 * on the way out rather than trusted not to be there.
 */
fun buildReport(report: DiagnosticsReport, capturedAt: String): String = buildString {
    appendLine("=== Crush Mobile ${report.appVersionName} (${report.versionCode}) ===")
    appendLine("captured: $capturedAt")
    appendLine()
    appendLine("--- device ---")
    appendLine("app version   : ${report.appVersionName} (versionCode ${report.versionCode})")
    appendLine("android       : ${report.androidRelease} (API ${report.sdkInt})")
    appendLine("device        : ${report.manufacturer} ${report.model}")
    appendLine("abis          : ${report.abis.joinToString(", ").ifBlank { "none reported" }}")
    appendLine()
    appendLine("--- engine ---")
    appendLine("binary        : ${if (report.engineBinaryPresent) "present" else "MISSING"}")
    appendLine("  path        : ${report.engineBinaryPath}")
    appendLine("state         : ${report.engineStateLabel}")
    appendLine("port          : ${report.enginePort ?: "none"}")
    appendLine(
        "responding    : " + when (report.engineResponding) {
            null -> "not checked"
            true -> "yes"
            false -> "no"
        } + (report.engineProbeNote?.let { " ($it)" } ?: "")
    )
    appendLine()
    appendLine("--- background ---")
    appendLine("active        : ${report.backgroundActive}")
    appendLine("service       : ${if (report.backgroundServiceRunning) "on" else "off"}")
    appendLine(
        "notifications : " + when (report.notificationsEnabled) {
            null -> "not checked"
            true -> "allowed"
            false -> "blocked"
        }
    )
    // Absent is the normal case: no start has failed. Only a real failure is
    // printed, so the report does not imply one happened.
    report.backgroundStartError?.let { appendLine("last error    : $it") }
    appendLine()
    appendLine("--- crash ---")
    if (report.crash == null) {
        appendLine("none recorded")
    } else {
        appendLine("source    : ${report.crash.source}")
        appendLine("captured  : ${report.crash.capturedAt}")
        appendLine()
        appendLine(report.crash.text)
    }
    appendLine()
    appendLine("--- recovered runs ---")
    if (report.recoveredRuns.isEmpty() && report.dismissedRecoveredRuns == 0) {
        appendLine("none recorded")
    } else {
        report.recoveredRuns.forEach { appendLine(it.line) }
        if (report.dismissedRecoveredRuns > 0) {
            // Count only: the user asked not to see these, but a developer
            // reading the report must not conclude they never existed.
            appendLine(
                "${report.dismissedRecoveredRuns} dismissed by user - " +
                    "records remain in the local database"
            )
        }
    }
    appendLine()
    appendLine("--- app log (${report.logTail.size} of ${report.logTotalLines} lines) ---")
    appendLine("path      : ${report.logPath ?: "(no log)"}")
    report.notes.forEach { appendLine("note      : $it") }
    appendLine()
    if (report.logTail.isEmpty()) {
        appendLine("(nothing recorded yet)")
    } else {
        if (report.logTruncatedForDisplay) {
            appendLine("(earlier lines omitted)")
        }
        report.logTail.forEach { appendLine(it) }
    }
}.let(::redactSecrets)

/**
 * Strips anything key-shaped from text bound for a third-party app.
 *
 * The patterns live in [AppLog.Masking] and are shared with the log WRITE path
 * (there is exactly one regex set): AppLog now masks every persisted line at
 * the sink, so this pass is belt-and-braces for assembled report fields - the
 * report still never trusts a log to have been written by a masking version.
 *
 * Deliberately blunt. A diagnostics report that silently mangled a stack trace
 * would be worse than one that dropped a rare legitimate token, and the only
 * strings that must never leave the device are the ones matching this.
 */
private fun redactSecrets(text: String): String = AppLog.Masking.mask(text)

/**
 * Pulls the most recent uncaught exception out of the app log.
 *
 * AppLog writes `<time> E/App: UNCAUGHT on '<thread>'` followed by the raw
 * stack trace on its own lines, because a Throwable is appended with a newline
 * rather than being re-prefixed. So the trace is every following line until the
 * next timestamped entry - hence the terminator regex, which mirrors AppLog's
 * own "HH:mm:ss.SSS L/TAG: " format.
 *
 * Returns null when the log has no crash, which on a fresh install is the
 * normal case and must not be presented as a failure.
 */
internal fun parseUncaughtFromLog(lines: List<String>): RecordedCrash? {
    val index = lines.indexOfLast { it.contains(UNCAUGHT_MARKER) }
    if (index < 0) return null
    var end = index + 1
    // containsMatchIn, NOT matches: `Regex.matches` demands the pattern cover the
    // WHOLE line, and the entry regex only describes the prefix. With `matches`
    // the terminator never fires and a crash trace swallows every later entry.
    while (end < lines.size && !ENTRY_PREFIX.containsMatchIn(lines[end])) end++
    val trace = lines.subList(index, end).joinToString("\n").trimEnd()
    // The header alone with no trace means the process died mid-write. Still
    // worth showing: "it crashed here" beats an empty section.
    val thread = Regex("UNCAUGHT on '([^']*)'").find(lines[index])
        ?.groupValues?.getOrNull(1).orEmpty()
    return RecordedCrash(
        source = "app.log (this run only - AppLog truncates on every launch)",
        capturedAt = lines[index].take(TIMESTAMP_LEN).ifBlank { "unknown time" },
        text = if (thread.isBlank()) trace else "thread: $thread\n$trace"
    )
}

private fun describeEngineState(state: EngineState?): String = when (state) {
    null -> "unknown (supervisor unavailable)"
    EngineState.Stopped -> "stopped"
    is EngineState.Starting -> "starting (attempt ${state.attempt})"
    is EngineState.Running ->
        "running (pid ${state.pid}, port ${state.port}, boot ${state.bootMs}ms)"
    // The detail carries an engine log tail, which belongs in the log section,
    // not inline here - inlining it would bury the reason. willRetry is the
    // useful bit: it distinguishes "will keep retrying" from "permanently dead".
    is EngineState.Failed ->
        "failed: ${state.reason} (will retry: ${if (state.willRetry) "yes" else "no"})"
}

/**
 * One GET against the engine over its Unix socket, with a short timeout.
 *
 * Kept here (not in the supervisor) because it is genuinely cheap and the
 * answer is worth having: a friend reporting "it says starting forever" is a
 * different bug from one reporting "no response", and nothing else on this
 * screen distinguishes them.
 *
 * The connection negotiates over the socket FILE (see [EngineSockets]); the old
 * HttpURLConnection-on-TCP probe is gone because the engine no longer binds
 * TCP. /v1/health is useless here - it returns 200 with an EMPTY body (recorded
 * in CrushEngine), so /v1/version is used for the same reason the engine uses
 * it. Timeouts are 1.2s rather than the supervisor's 5s: this is a UI refresh,
 * and a user staring at a spinner for five seconds is a worse experience than an
 * inconclusive answer.
 *
 * Returns true on 200, false when the socket answered with another status, and
 * null when nothing answered within the timeout (which also covers the socket
 * file not being on disk yet). Today EngineSockets.probe folds a non-2xx
 * answer into null, so false is defensive shape kept for the Boolean? contract
 * the report field promises. The trichotomy is presented via engineProbeNote
 * rather than a second boolean, because "slow" and "dead" have different causes
 * and the supervisor's KDoc explains why a busy engine looks dead here.
 */
private suspend fun probeEngineViaSocket(appContext: Context): Boolean? =
    EngineSockets.probe(
        EngineSockets.socketPath(appContext),
        "/v1/version",
        PROBE_TIMEOUT_MS,
        PROBE_TIMEOUT_MS
    )?.let { it == 200 }

/** Shown on screen and copied. 200 is the brief's cap and also a sane paste size. */
private const val LOG_LINES_SHOWN = 200
/** Probe timeouts, deliberately below the supervisor's 5s: this is a UI refresh. */
private const val PROBE_TIMEOUT_MS: Long = 1_200
private const val UNCAUGHT_MARKER = "UNCAUGHT on '"
private const val TIMESTAMP_LEN = 12

/** Matches AppLog's `HH:mm:ss.SSS L/TAG: ` prefix, used as a record terminator. */
private val ENTRY_PREFIX = Regex("""^\d{2}:\d{2}:\d{2}\.\d{3} [DIWE]/\S+: """)
package com.crush.mobile.ui.screens.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Chat-side copy/share/save surface (owner-directed follow-up to the Gate-2
 * export proof, which closed the CODE side: Review -> Export a copy, byte-exact
 * on device).
 *
 * In Chat mode the engine cannot create files at all (deny-ALL tool policy,
 * S-01, in the capabilities ledger), so there is no generated FILE to
 * download - what the model generates is TEXT in the transcript: fenced code
 * blocks and whole markdown messages. Copy is the clipboard. A whole message
 * can also go to another app through the platform share sheet. Only a code
 * block can be turned into a file - where THE USER says, via a SAF
 * CreateDocument picker, the same launcher pattern the Review screen
 * device-proved (bf5019a). The earlier "Save as Markdown" for whole messages
 * was removed (owner, 2026-12-13): on a phone it duplicated Copy.
 *
 * BOUNDARY, stated precisely: this is app-side only. The engine never sees
 * these actions, S-01's fail-closed chat policy is untouched, no tool fires,
 * nothing lands in any workspace, and no Review card is created. The bytes
 * written or shared are exactly the text the model emitted, so a save is
 * byte-exact by construction - the same semantics the Review export holds for
 * disk files.
 */

/**
 * The EXACT block text the model emitted - never the display-trimmed copy.
 * CODE_MAX_LINES bounds layout per frame; the saved artifact is the full
 * block, or the truncation would silently lie inside a file with our name
 * on it.
 */
internal fun codeBlockContent(block: MdBlock.Code): String =
    block.lines.joinToString("\n")

/**
 * Suggested display name for one code block, from the fence's language tag.
 * The tag is a HINT, not a promise: the picker's name field stays editable,
 * so the user can rename before the write. An unfamiliar tag falls back to
 * the sanitized tag itself (sanitized to filename-safe characters and
 * length-capped - a fence tag is model output, so never trust its shape),
 * and a missing tag collapses to "txt".
 */
internal fun codeSaveName(lang: String?): String {
    val ext = when (lang?.trim()?.lowercase(Locale.US)) {
        "python", "py", "python3" -> "py"
        "javascript", "js", "node", "jsx" -> "js"
        "typescript", "ts", "tsx" -> "ts"
        "kotlin", "kt" -> "kt"
        "java" -> "java"
        "json" -> "json"
        "yaml", "yml" -> "yml"
        "bash", "sh", "shell", "zsh", "shell-session", "console" -> "sh"
        "markdown", "md" -> "md"
        "html" -> "html"
        "css" -> "css"
        "rust", "rs" -> "rs"
        "go", "golang" -> "go"
        "c" -> "c"
        "cpp", "c++" -> "cpp"
        "csharp", "cs", "c#" -> "cs"
        "swift" -> "swift"
        "ruby", "rb" -> "rb"
        "php" -> "php"
        "sql" -> "sql"
        "xml" -> "xml"
        "toml" -> "toml"
        "diff" -> "diff"
        null, "" -> "txt"
        else -> lang.orEmpty().trim()
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9_-]"), "").take(12)
            .ifBlank { "txt" }
    }
    return "code.$ext"
}

/** One save waiting between the launch call and the picker's reply. */
private data class PendingChatSave(val content: String, val successToast: String)

/**
 * The SAF write pocket for the chat surface: call the returned lambda with
 * (suggestedName, content) and the picker opens; the reply writes the exact
 * bytes and answers with one Toast, mirroring ReviewScreen's proven
 * contract - the pending payload rides composition state because the
 * launcher reply callback cannot take call-time arguments:
 * - user-cancel / dismissed picker: the pending save clears silently; no
 *   Toast, no error - a cancel is a decision, not a failure.
 * - destination refuses a stream / I/O error: one precise failure sentence,
 *   never a silent loss.
 */
@Composable
internal fun rememberChatTextSaver(): (name: String, content: String) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<PendingChatSave?>(null) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        val save = pending
        pending = null
        if (uri == null || save == null) return@rememberLauncherForActivityResult
        scope.launch {
            val failure = withContext(Dispatchers.IO) {
                try {
                    val stream = context.contentResolver.openOutputStream(uri)
                        ?: return@withContext "Save failed: the destination refused a write stream."
                    stream.use { it.write(save.content.toByteArray(Charsets.UTF_8)) }
                    null
                } catch (e: Exception) {
                    "Save failed: ${e.message ?: e.javaClass.simpleName}."
                }
            }
            Toast.makeText(context, failure ?: save.successToast, Toast.LENGTH_SHORT).show()
        }
    }
    return { name, content ->
        pending = PendingChatSave(content, "Saved $name.")
        launcher.launch(name)
    }
}

/**
 * Copy text verbatim to the clipboard with one plain-language Toast. Toast
 * from a click handler (main thread here) is the accepted pattern for
 * chat-surface feedback - the screen has no transient-sentence slot like the
 * Review screen's.
 */
internal fun copyToClipboard(
    clipboard: androidx.compose.ui.platform.ClipboardManager,
    context: Context,
    text: String,
    toast: String,
) {
    clipboard.setText(AnnotatedString(text))
    Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
}

/**
 * Hand the whole message to another app through the platform share sheet.
 *
 * Owner, 2026-12-13: "Save as Markdown" was doing the same job as Copy for a
 * chat reply, so the row now offers the action a phone actually needs - send
 * the text to another app. The bytes shared are the message's emitted text,
 * never a display-trimmed copy, and nothing leaves the device until the user
 * picks a target in the chooser.
 *
 * A chooser can fail only when the ROM has nothing able to accept text; that
 * is a real failure and gets one precise sentence, never a silent no-op.
 */
internal fun shareText(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    val opened = try {
        context.startActivity(Intent.createChooser(send, "Share message"))
        true
    } catch (e: Exception) {
        // No activity/app able to take the intent, or a non-activity context.
        false
    }
    if (!opened) {
        Toast.makeText(context, "No app available to share to.", Toast.LENGTH_SHORT).show()
    }
}

/**
 * The whole-message row under a completed assistant bubble: "Copy message"
 * and "Share". Buttons, not gestures: long-press surfaces hide from new users
 * on a phone, and the Review screen's TextButton grammar is what the app
 * already reads. Rendered only for completed assistant text - a streaming
 * bubble shares half-drawn content and a failed turn's recovery affordance is
 * Retry, not share.
 */
@Composable
internal fun MessageActionsRow(
    text: String,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    Row(modifier = Modifier.padding(top = 2.dp, start = 2.dp)) {
        TextButton(
            onClick = {
                copyToClipboard(clipboard, context, text, "Copied message.")
            },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
        ) {
            Text("Copy message", style = MaterialTheme.typography.labelSmall)
        }
        TextButton(
            onClick = { shareText(context, text) },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
        ) {
            Text("Share", style = MaterialTheme.typography.labelSmall)
        }
    }
}


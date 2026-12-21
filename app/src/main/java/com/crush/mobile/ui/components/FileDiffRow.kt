package com.crush.mobile.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.crush.mobile.domain.file.DiffLine
import com.crush.mobile.domain.file.FileDiff
import com.crush.mobile.ui.theme.CrushType
import com.crush.mobile.ui.theme.LocalCrushColors
import com.crush.mobile.ui.theme.LocalDiffColors

// internal: the Review surface (P4 v1) re-renders each diff with this exact
// row, so "what you review" and "what you revert against" are the same bytes.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileDiffRow(diff: FileDiff) {
    var expanded by remember(diff.path) { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                // Role.Button + a spoken state (analysis §4 P2): a tap-only
                // row otherwise reads as plain text to TalkBack, with no
                // affordance and no hint that tapping reveals the diff.
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics {
                    stateDescription = if (expanded) "expanded" else "collapsed"
                }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Path first, stat second: WHAT changed is more useful than how much.
            Text(
                diff.path,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val tint = when {
                diff.deleted -> MaterialTheme.colorScheme.error
                diff.created -> LocalCrushColors.current.success
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Text(
                when {
                    diff.created -> "new"
                    diff.deleted -> "deleted"
                    diff.tooLarge -> "${diff.stat()} (large)"
                    else -> diff.stat()
                },
                style = MaterialTheme.typography.labelSmall,
                color = tint
            )
        }

        if (expanded) {
            Column(
                Modifier
                    .padding(bottom = 6.dp)
            ) {
                if (diff.hunks.isEmpty()) {
                    Text(
                        if (diff.tooLarge) "Too large to diff line by line."
                        else "No line-level change.",
                        style = MaterialTheme.typography.labelSmall
                    )
                } else {
                    diff.hunks.forEach { hunk ->
                        val beforeCount = hunk.lines.count {
                            it.kind != DiffLine.Kind.ADDED
                        }
                        val afterCount = hunk.lines.count {
                            it.kind != DiffLine.Kind.REMOVED
                        }
                        Text(
                            "@@ -${hunk.beforeStart},$beforeCount " +
                                "+${hunk.afterStart},$afterCount @@",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        // Monospace, and each line keeps its own number. A diff
                        // without line numbers is decoration.
                        hunk.lines.forEach { line ->
                            val rowBg = when (line.kind) {
                                DiffLine.Kind.ADDED -> LocalDiffColors.current.addedBg
                                DiffLine.Kind.REMOVED -> LocalDiffColors.current.removedBg
                                DiffLine.Kind.CONTEXT -> Color.Transparent
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .background(rowBg)
                            ) {
                                Text(
                                    (line.beforeLine ?: line.afterLine)?.toString() ?: "",
                                    style = CrushType.code,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(40.dp)
                                )
                                val lineTint = when (line.kind) {
                                    DiffLine.Kind.ADDED -> LocalDiffColors.current.added
                                    DiffLine.Kind.REMOVED -> LocalDiffColors.current.removed
                                    DiffLine.Kind.CONTEXT -> MaterialTheme.colorScheme.onSurface
                                }
                                Text(
                                    when (line.kind) {
                                        DiffLine.Kind.ADDED -> "+ ${line.text}"
                                        DiffLine.Kind.REMOVED -> "- ${line.text}"
                                        DiffLine.Kind.CONTEXT -> "  ${line.text}"
                                    },
                                    style = CrushType.code,
                                    color = lineTint
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}


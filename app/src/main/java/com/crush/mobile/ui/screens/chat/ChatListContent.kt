package com.crush.mobile.ui.screens.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.crush.mobile.ui.components.CrushBanner
import com.crush.mobile.ui.components.CrushButton
import com.crush.mobile.ui.components.CrushButtonVariant
import com.crush.mobile.ui.components.CrushCard
import com.crush.mobile.ui.components.CrushEmptyState
import com.crush.mobile.ui.components.CrushLoadingRow
import com.crush.mobile.ui.components.CrushTone
import com.crush.mobile.ui.theme.CrushSpacing
import com.crush.mobile.ui.theme.CrushType
import com.crush.mobile.ui.theme.LocalCrushColors

/**
 * V2-5 IA: the list-first home for both modes (owner sketch, 2026-11-20).
 *
 * Crush Chat shows the legacy workspace's chats; Crush Code shows the active
 * project's sessions. It is the same projected [ChatViewState] and the same
 * [ChatAction] sink - no second source of truth.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatListContent(
    state: ChatViewState,
    onAction: (ChatAction) -> Unit,
) {
    val isCode = state.binding.kind == BindingKind.Project
    val title = if (isCode) {
        state.binding.projectLabel?.takeIf { it.isNotBlank() } ?: "Crush Code"
    } else {
        "Crush Chat"
    }
    val now = rememberTickingNowMs()

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            title,
                            style = CrushType.section,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        // 2026-12-12 (owner): the two lists must state their
                        // different purposes, not just their names. A chat is
                        // conversation-only; a Code session drives an agent
                        // with file and command access inside the project.
                        Text(
                            if (isCode) {
                                "Agent sessions \u00b7 files and commands"
                            } else {
                                "Conversations \u00b7 no tool access"
                            },
                            style = CrushType.metadata,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    if (isCode) {
                        TextButton(onClick = { onAction(ChatAction.OpenReview) }) {
                            Text("Review", style = CrushType.control)
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = CrushSpacing.lg)
        ) {
            Spacer(Modifier.height(CrushSpacing.sm))
            CrushButton(
                text = if (isCode) "New session" else "New chat",
                onClick = { onAction(ChatAction.NewChat) },
                modifier = Modifier.fillMaxWidth(),
                variant = CrushButtonVariant.Primary,
            )
            Spacer(Modifier.height(CrushSpacing.md))

            // V2-16: a dedicated recovery lever whenever the bound instance
            // has no confirmed live engine. New session / first keystroke stay
            // secondary paths. Hidden only on a Running sample for this key.
            if (state.run.engineStartable) {
                CrushButton(
                    text = "Start engine",
                    onClick = { onAction(ChatAction.StartEngine) },
                    modifier = Modifier.fillMaxWidth(),
                    variant = CrushButtonVariant.Secondary,
                )
                state.run.engineStartError?.let { reason ->
                    Spacer(Modifier.height(CrushSpacing.sm))
                    Text(
                        reason,
                        style = CrushType.metadata,
                        color = LocalCrushColors.current.error,
                    )
                }
                Spacer(Modifier.height(CrushSpacing.md))
            }

            // A2 remediation: a recovered record is only honest if the user
            // can see its outcome. The list keeps one compact entry; the
            // per-run detail lives in Diagnostics so interrupted runs cannot
            // bury the chats themselves.
            val recovered = state.notice.recovered
            if (recovered.isNotEmpty()) {
                val needsAction = recovered.any { it.requiresUserAction }
                CrushBanner(
                    text = buildString {
                        append(recovered.size)
                        append(if (recovered.size == 1) " recovered run" else " recovered runs")
                        append(
                            when {
                                needsAction && recovered.size == 1 -> " needs your decision."
                                needsAction -> " need your decision."
                                else -> " recorded."
                            }
                        )
                        append(" Details are in Diagnostics.")
                    },
                    tone = if (needsAction) CrushTone.Warning else CrushTone.Neutral,
                    actionLabel = "View",
                    onAction = { onAction(ChatAction.OpenDiagnostics) },
                )
                Spacer(Modifier.height(CrushSpacing.md))
            }

            val list = state.session.list
            val engineReady = state.run.engineReady
            when {
                list.loading && list.items.isEmpty() -> CrushLoadingRow(
                    text = if (isCode) "Loading sessions..." else "Loading chats...",
                    modifier = Modifier.padding(vertical = CrushSpacing.lg)
                )

                list.items.isEmpty() && (!engineReady || list.unavailable) -> {
                    val modelError = state.model.catalogue.error
                    // Device 2026-12-06: `engineReady == false` is NOT "the
                    // engine is not running". A live engine whose model probe
                    // failed used to be described as a dead engine, hiding the
                    // one fact the user can act on. Prefer the model verdict
                    // when a live instance is bound; the stopped-engine copy
                    // stands when the projection says the engine is startable.
                    if (modelError != null && !state.run.engineStartable) {
                        CrushBanner(
                            text = if (isCode) {
                                "Sessions aren't available. The agent has no model it can call."
                            } else {
                                "Chats aren't available. The agent has no model it can call."
                            },
                            tone = CrushTone.Warning,
                        )
                        Spacer(Modifier.height(CrushSpacing.md))
                        Text(
                            modelError,
                            style = CrushType.body,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        CrushBanner(
                            text = if (isCode) {
                                "Sessions aren't available. Start one to connect this project's engine."
                            } else {
                                "Chats aren't available. Start one to connect the engine."
                            },
                            tone = CrushTone.Warning,
                        )
                        Spacer(Modifier.height(CrushSpacing.md))
                        Text(
                            if (isCode) {
                                "The project engine is not running, so its session list has not been loaded."
                            } else {
                                "The Chat engine is not running, so the chat list has not been loaded."
                            },
                            style = CrushType.body,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                list.items.isEmpty() -> CrushEmptyState(
                    title = if (isCode) "No sessions yet" else "No chats yet",
                    body = if (isCode) {
                        "Start a session in this project. Its conversation stays on this project's engine."
                    } else {
                        "Start a chat. Crush Chat answers questions without running tools."
                    },
                )

                else -> LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(CrushSpacing.sm),
                    modifier = Modifier.weight(1f)
                ) {
                    items(list.items, key = { it.id }) { session ->
                        SessionRow(
                            session = session,
                            nowMs = now,
                            isCode = isCode,
                            onClick = { onAction(ChatAction.SelectSession(session.id)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionRow(
    session: SessionItem,
    nowMs: Long,
    isCode: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalCrushColors.current
    CrushCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 2026-12-12 (owner): a chat row and a Code-session row must be
            // distinguishable at a glance. The bottom-nav metaphors are reused
            // deliberately: a conversation (Forum) vs a project session
            // (Folder), with the Code one in the accent colour.
            Icon(
                imageVector = if (isCode) Icons.Filled.Folder else Icons.Filled.Forum,
                contentDescription = null,
                tint = if (isCode) colors.accent else colors.muted,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(CrushSpacing.sm))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        session.label,
                        style = CrushType.body,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (session.isActive) {
                        Spacer(Modifier.width(CrushSpacing.sm))
                        Icon(
                            Icons.Default.Check,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(CrushSpacing.xs))
                        Text("Current", style = CrushType.metadata, color = colors.muted)
                    }
                }
                val detail = SessionList.detail(
                    messageCount = session.messageCount,
                    cost = session.cost,
                    isBusy = session.isBusy,
                    updatedAt = session.updatedAt,
                    nowMs = nowMs,
                )
                if (detail.isNotEmpty()) {
                    Text(
                        detail,
                        style = CrushType.metadata,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}



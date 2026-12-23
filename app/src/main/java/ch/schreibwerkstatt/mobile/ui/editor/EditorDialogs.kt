package ch.schreibwerkstatt.mobile.ui.editor

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import ch.schreibwerkstatt.mobile.R
import ch.schreibwerkstatt.mobile.editor.EditorEvent
import ch.schreibwerkstatt.mobile.ui.components.formatServerTime

/**
 * Konflikt-Dialog (409): zeigt beide Fassungen; „Server übernehmen" fragt vor dem
 * Verwerfen der eigenen nochmals nach.
 */
@Composable
internal fun ConflictDialog(
    conflict: EditorEvent.Conflict,
    state: EditorUiState,
    onDismiss: () -> Unit,
    onRetryPreview: () -> Unit,
    onKeepLocal: () -> Unit,
    onLoadServer: () -> Unit,
) {
    var showDiscardConfirm by rememberSaveable { mutableStateOf(false) }
    val editorName = conflict.serverEditorName ?: stringResource(R.string.editor_conflict_someone)
    val updatedAt = conflict.serverUpdatedAt?.let(::formatServerTime)
        ?: stringResource(R.string.editor_conflict_unknown_time)
    val emptyLabel = stringResource(R.string.editor_conflict_empty)
    val busy = state.resolving
    val localText = state.conflictLocalText
    val serverText = state.conflictServerText
    AlertDialog(
        // Kein Schliessen per Antippen daneben: der Konflikt verlangt eine bewusste
        // Wahl. Zurück-Taste schliesst weiterhin (Topbar-Hinweis öffnet erneut).
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.editor_conflict_title)) },
        text = {
            Column {
                Text(stringResource(R.string.editor_conflict_message, editorName, updatedAt))
                Spacer(Modifier.height(16.dp))
                when {
                    state.conflictLoading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.editor_conflict_loading))
                    }
                    // Vorschau nicht ladbar (z.B. offline): kein irreführendes
                    // «(leer)» für beide Fassungen, sondern Hinweis + erneuter Versuch.
                    state.conflictPreviewFailed || localText == null || serverText == null -> Column {
                        Text(
                            stringResource(R.string.editor_conflict_preview_failed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = onRetryPreview, enabled = !busy) {
                            Text(stringResource(R.string.editor_conflict_preview_retry))
                        }
                    }
                    else -> {
                        ConflictVersionBlock(
                            label = stringResource(R.string.editor_conflict_your_version),
                            text = localText.ifBlank { emptyLabel },
                        )
                        Spacer(Modifier.height(12.dp))
                        ConflictVersionBlock(
                            label = stringResource(R.string.editor_conflict_server_version),
                            text = serverText.ifBlank { emptyLabel },
                        )
                    }
                }
            }
        },
        confirmButton = {
            // Destruktiv (verwirft die lokale Fassung) → Fehlerfarbe + Rückfrage.
            TextButton(
                onClick = { showDiscardConfirm = true },
                enabled = !busy,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.editor_conflict_load_server)) }
        },
        dismissButton = {
            // Eigene Fassung durchsetzen (überschreibt den Server). Der Editor zeigt
            // sie bereits an, daher kein setPage nötig.
            TextButton(onClick = onKeepLocal, enabled = !busy) {
                Text(stringResource(R.string.editor_conflict_keep_local))
            }
        },
    )

    // Rückfrage vor „Server übernehmen": die lokale Fassung geht unwiderruflich verloren.
    if (showDiscardConfirm) {
        AlertDialog(
            onDismissRequest = { showDiscardConfirm = false },
            properties = DialogProperties(dismissOnClickOutside = false),
            title = { Text(stringResource(R.string.editor_conflict_discard_title)) },
            text = { Text(stringResource(R.string.editor_conflict_discard_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDiscardConfirm = false
                        onLoadServer()
                    },
                    enabled = !state.resolving,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.editor_conflict_discard_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

/**
 * Eine beschriftete, scrollbare Fassung im Konflikt-Vergleich. Höhe gedeckelt,
 * damit der Dialog auch bei langem Text handhabbar bleibt.
 */
@Composable
private fun ConflictVersionBlock(label: String, text: String) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(4.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 140.dp)
                .border(
                    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    RoundedCornerShape(8.dp),
                )
                .verticalScroll(rememberScrollState())
                .padding(10.dp),
        ) {
            Text(text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Vor erneuter Anfrage erklären, wozu das Diktat das Mikrofon braucht. */
@Composable
internal fun MicRationaleDialog(onDismiss: () -> Unit, onRequest: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.editor_mic_rationale_title)) },
        text = { Text(stringResource(R.string.editor_mic_rationale_message)) },
        confirmButton = {
            TextButton(onClick = onRequest) { Text(stringResource(R.string.editor_mic_grant)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/** Berechtigung dauerhaft abgelehnt: in die App-Einstellungen leiten. */
@Composable
internal fun MicBlockedDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.editor_mic_rationale_title)) },
        text = { Text(stringResource(R.string.editor_mic_blocked)) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    )
                )
            }) { Text(stringResource(R.string.editor_mic_open_settings)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

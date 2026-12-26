package ch.schreibwerkstatt.mobile.ui.editor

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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import ch.schreibwerkstatt.mobile.R
import ch.schreibwerkstatt.mobile.ui.components.ConfirmDialog
import ch.schreibwerkstatt.mobile.ui.components.formatServerTime

/**
 * Konflikt-Dialog (409): zeigt beide Fassungen; „Server übernehmen" fragt vor dem
 * Verwerfen der eigenen nochmals nach.
 */
@Composable
internal fun ConflictDialog(
    conflict: ConflictUi,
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
    val busy = conflict.resolving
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
                when (val preview = conflict.preview) {
                    ConflictPreviewUi.Loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.editor_conflict_loading))
                    }
                    // Vorschau nicht ladbar (z.B. offline): kein irreführendes
                    // «(leer)» für beide Fassungen, sondern Hinweis + erneuter Versuch.
                    ConflictPreviewUi.Failed -> Column {
                        Text(
                            stringResource(R.string.editor_conflict_preview_failed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = onRetryPreview, enabled = !busy) {
                            Text(stringResource(R.string.editor_conflict_preview_retry))
                        }
                    }
                    is ConflictPreviewUi.Ready -> {
                        ConflictVersionBlock(
                            label = stringResource(R.string.editor_conflict_your_version),
                            text = preview.local.ifBlank { emptyLabel },
                        )
                        Spacer(Modifier.height(12.dp))
                        ConflictVersionBlock(
                            label = stringResource(R.string.editor_conflict_server_version),
                            text = preview.server.ifBlank { emptyLabel },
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
        ConfirmDialog(
            title = stringResource(R.string.editor_conflict_discard_title),
            text = stringResource(R.string.editor_conflict_discard_message),
            confirmLabel = stringResource(R.string.editor_conflict_discard_confirm),
            onConfirm = {
                showDiscardConfirm = false
                onLoadServer()
            },
            onDismiss = { showDiscardConfirm = false },
            destructive = true,
            confirmEnabled = !busy,
            dismissOnClickOutside = false,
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

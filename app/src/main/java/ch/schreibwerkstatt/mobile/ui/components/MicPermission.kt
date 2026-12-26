package ch.schreibwerkstatt.mobile.ui.components

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import ch.schreibwerkstatt.mobile.R

/**
 * Berechtigungs-Gate fürs Diktat. Die zurückgegebene Funktion ruft [onGranted] direkt auf,
 * wenn das Mikrofon erlaubt ist; sonst fragt sie an — nach einer früheren Ablehnung zuerst
 * mit Begründung. Ist die Berechtigung dauerhaft abgelehnt («Nicht mehr fragen»), führt ein
 * Dialog in die App-Einstellungen. [onDenied] meldet eine einfache Ablehnung.
 */
@Composable
fun rememberMicPermissionGate(onGranted: () -> Unit, onDenied: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val activity = context as? Activity
    var showRationale by rememberSaveable { mutableStateOf(false) }
    var showBlocked by rememberSaveable { mutableStateOf(false) }

    fun mayExplain() = activity != null &&
        ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        when {
            granted -> onGranted()
            // Nach der Anfrage keine Begründung mehr erlaubt → dauerhaft abgelehnt.
            activity != null && !mayExplain() -> showBlocked = true
            else -> onDenied()
        }
    }

    if (showRationale) {
        ConfirmDialog(
            title = stringResource(R.string.editor_mic_rationale_title),
            text = stringResource(R.string.editor_mic_rationale_message),
            confirmLabel = stringResource(R.string.editor_mic_grant),
            onConfirm = {
                showRationale = false
                launcher.launch(Manifest.permission.RECORD_AUDIO)
            },
            onDismiss = { showRationale = false },
        )
    }
    if (showBlocked) {
        ConfirmDialog(
            title = stringResource(R.string.editor_mic_rationale_title),
            text = stringResource(R.string.editor_mic_blocked),
            confirmLabel = stringResource(R.string.editor_mic_open_settings),
            onConfirm = {
                showBlocked = false
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    )
                )
            },
            onDismiss = { showBlocked = false },
        )
    }

    return {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        when {
            granted -> onGranted()
            mayExplain() -> showRationale = true
            else -> launcher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}

package ch.schreibwerkstatt.mobile.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ch.schreibwerkstatt.mobile.R
import kotlin.math.max
import kotlin.math.sin

/**
 * Bodennahe Statusleiste während des Diktats. Beim Aufnehmen zeigt sie eine
 * lebendige Pegel-Anzeige (reagiert auf [level]) und „Höre zu …"; während der
 * Transkription einen Spinner. Tippen beendet die Aufnahme. Gleitet sanft ein
 * und aus, sobald sich der Zustand ändert.
 */
@Composable
internal fun DictationStatusBar(
    recording: Boolean,
    transcribing: Boolean,
    level: Float,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = recording || transcribing,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = modifier,
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            tonalElevation = 3.dp,
            shadowElevation = 6.dp,
            // Als Live-Region zusammengefasst: TalkBack sagt „Höre zu …" bzw.
            // „Transkribiere …" an, sobald der Streifen erscheint. Beim Aufnehmen
            // ist er antippbar zum Beenden (wie der FAB) – mit Aktionslabel & Rolle.
            modifier = Modifier
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                .then(
                    if (recording) {
                        Modifier.clickable(
                            onClickLabel = stringResource(R.string.editor_stop),
                            role = Role.Button,
                            onClick = onStop,
                        )
                    } else {
                        Modifier
                    }
                ),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                if (transcribing) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Text(
                        stringResource(R.string.editor_transcribing),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    LevelEqualizer(
                        level = level,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Column {
                        Text(
                            stringResource(R.string.editor_listening),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            stringResource(R.string.editor_listening_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Fünf-Balken-Equalizer, der auf den Mikrofon-Pegel reagiert. Eine endlose
 * Wellen-Phase moduliert die Balken zeitversetzt, damit die Anzeige auch bei
 * konstantem Pegel „atmet"; ein Pegel-Boden hält sie bei Stille lebendig.
 */
@Composable
private fun LevelEqualizer(level: Float, color: Color) {
    val transition = rememberInfiniteTransition(label = "eq")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2f * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase",
    )
    val bars = 5
    val maxHeight = 22.dp
    val barWidth = 4.dp
    val amplitude = max(level, 0.10f) // Boden, damit es bei Stille leicht pulst.
    Row(
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.height(maxHeight),
    ) {
        repeat(bars) { i ->
            val wave = (sin(phase + i * 0.9f) * 0.5f + 0.5f) // 0..1
            val fraction = (0.18f + 0.82f * amplitude * wave).coerceIn(0.12f, 1f)
            Box(
                Modifier
                    .width(barWidth)
                    .height(maxHeight * fraction)
                    .clip(CircleShape)
                    .background(color),
            )
        }
    }
}

package ch.schreibwerkstatt.mobile.audio

import kotlinx.coroutines.delay

/**
 * Einfache Sprechpausen-Erkennung (VAD) für ein Diktat-Segment: fragt laufend die
 * Spitzenamplitude ab, meldet einen geglätteten Pegel für die Anzeige und endet nach einer
 * Pause im Anschluss an Gesprochenes oder an der Maximaldauer (Schutz vor dem
 * 5-MB-Limit des Servers).
 */
class SilenceDetector(
    /** Ab dieser Spitzenamplitude (0..32767) gilt das Segment als „Sprache". */
    private val speechAmplitude: Int,
    private val maxSegmentMs: Long,
    private val pollMs: Long = 150L,
) {
    /**
     * Wartet, bis das Segment zu Ende ist. true = Pause oder Maximaldauer erreicht, der
     * Aufrufer soll transkribieren; false = die Aufnahme wurde anderswo beendet.
     */
    suspend fun awaitSegmentEnd(
        isRecording: () -> Boolean,
        amplitude: () -> Int,
        onLevel: (Float) -> Unit,
    ): Boolean {
        var spoke = false
        var silentMs = 0L
        var elapsedMs = 0L
        var level = 0f
        while (isRecording()) {
            delay(pollMs)
            elapsedMs += pollMs
            val a = amplitude()
            // Geglättet, damit die Anzeige nicht flackert.
            level += ((a / LEVEL_FULL_SCALE).coerceIn(0f, 1f) - level) * LEVEL_SMOOTHING
            onLevel(level)
            if (a >= speechAmplitude) {
                spoke = true
                silentMs = 0L
            } else {
                silentMs += pollMs
            }
            if ((spoke && silentMs >= SILENCE_HANGOVER_MS) || elapsedMs >= maxSegmentMs) return true
        }
        return false
    }

    private companion object {
        /** Stille nach Sprache, die ein Segment beendet. */
        const val SILENCE_HANGOVER_MS = 2_000L
        /** Amplitude, die in der Pegel-Anzeige als Vollausschlag gilt. */
        const val LEVEL_FULL_SCALE = 12_000f
        /** Glättung (0..1); höher = reaktiver. */
        const val LEVEL_SMOOTHING = 0.4f
    }
}

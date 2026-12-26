package ch.schreibwerkstatt.mobile.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Aufnahme eines Segments und dessen Transkription ([DictationController]). */
interface DictationRecorder {
    val isRecording: Boolean
    /** Spitzen-Amplitude (0..32767) seit dem letzten Aufruf; 0 ohne laufende Aufnahme. */
    fun currentAmplitude(): Int
    fun startRecording(): Result<Unit>
    suspend fun stopAndTranscribe(bookId: Long, pageId: Long?): Result<String>
    /** Aufnahme verwerfen. */
    fun cancel()
}

data class DictationState(
    val recording: Boolean = false,
    val transcribing: Boolean = false,
    /** Live-Pegel des Mikrofons (0..1) während der Aufnahme. */
    val level: Float = 0f,
)

/** Buch und (falls bekannt) Abschnitt, denen ein Diktat zugeordnet wird. */
data class DictationTarget(val bookId: Long, val pageId: Long?)

/**
 * Ablauf eines Diktats, gemeinsam für Editor und Ideen-Erfassen: Start/Stopp per Knopf,
 * automatisches Ende nach einer Sprechpause oder an der Maximaldauer, Transkription, Pegel.
 * Zuhause im ViewModel; nur vom Main-Thread aufrufen.
 */
class DictationSession(
    private val recorder: DictationRecorder,
    private val silence: SilenceDetector,
    private val scope: CoroutineScope,
    /** Beim Ende der Aufnahme gelesen; null → die Aufnahme wird verworfen. */
    private val target: () -> DictationTarget?,
    /** Erkannter Text, nie leer. */
    private val onText: (String) -> Unit,
    private val onRecordFailed: (Throwable) -> Unit,
    private val onTranscribeFailed: (Throwable) -> Unit,
) {
    private val _state = MutableStateFlow(DictationState())
    val state: StateFlow<DictationState> = _state.asStateFlow()

    /** Läuft, solange ein Segment auf eine Sprechpause überwacht wird. */
    private var monitor: Job? = null

    fun toggle() {
        when {
            _state.value.transcribing -> Unit
            recorder.isRecording -> {
                stopMonitor()
                transcribe()
            }
            else -> recorder.startRecording()
                .onSuccess {
                    _state.update { it.copy(recording = true, level = 0f) }
                    monitor = scope.launch { awaitSegmentEnd() }
                }
                .onFailure(onRecordFailed)
        }
    }

    /** Laufende Aufnahme verwerfen; eine schon laufende Transkription wird noch geliefert. */
    fun cancel() {
        stopMonitor()
        if (!recorder.isRecording) return
        recorder.cancel()
        _state.update { it.copy(recording = false, level = 0f) }
    }

    private fun stopMonitor() {
        monitor?.cancel()
        monitor = null
    }

    private suspend fun awaitSegmentEnd() {
        val ended = silence.awaitSegmentEnd(
            isRecording = { recorder.isRecording },
            amplitude = recorder::currentAmplitude,
            onLevel = { level -> _state.update { it.copy(level = level) } },
        )
        if (ended) {
            monitor = null
            transcribe()
        }
    }

    private fun transcribe() {
        if (!recorder.isRecording) return
        val t = target() ?: return cancel()
        _state.update { DictationState(transcribing = true) }
        scope.launch {
            val result = recorder.stopAndTranscribe(t.bookId, t.pageId)
            _state.update { it.copy(transcribing = false) }
            result
                .onSuccess { text -> if (text.isNotBlank()) onText(text) }
                .onFailure(onTranscribeFailed)
        }
    }
}

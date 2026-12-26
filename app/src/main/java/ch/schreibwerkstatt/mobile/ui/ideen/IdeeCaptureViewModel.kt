package ch.schreibwerkstatt.mobile.ui.ideen

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import ch.schreibwerkstatt.mobile.ServiceLocator
import ch.schreibwerkstatt.mobile.audio.DictationRecorder
import ch.schreibwerkstatt.mobile.audio.DictationSession
import ch.schreibwerkstatt.mobile.audio.DictationState
import ch.schreibwerkstatt.mobile.audio.DictationTarget
import ch.schreibwerkstatt.mobile.audio.SilenceDetector
import ch.schreibwerkstatt.mobile.data.db.BookEntity
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import ch.schreibwerkstatt.mobile.data.repo.ContentRepository
import ch.schreibwerkstatt.mobile.data.repo.CreateIdeaResult
import ch.schreibwerkstatt.mobile.data.repo.IdeenRepository
import ch.schreibwerkstatt.mobile.ui.components.UiError
import ch.schreibwerkstatt.mobile.ui.components.toUiError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class IdeeCaptureState(
    val text: String = "",
    val bookId: Long? = null,
    val place: IdeePlace = IdeePlace.Book,
    val saving: Boolean = false,
    val result: CreateIdeaResult? = null,
    /** Einmalige Fehlermeldung (Diktat). */
    val message: UiError? = null,
)

/**
 * Schnell-Erfassen einer Idee. Erreichbar aus der Ideen-Liste (Buch vorgewählt),
 * App-Shortcut, Schnelleinstellungs-Kachel und „Teilen → Als Idee" (Buch = das zuletzt
 * benutzte). Speichert über [IdeenRepository.create] — ohne Netz vorgemerkt, nie verloren.
 */
class IdeeCaptureViewModel(
    private val content: ContentRepository,
    private val ideen: IdeenRepository,
    private val settings: SettingsStore,
    recorder: DictationRecorder,
    /** Eingaben überleben auch einen Prozess-Tod. */
    private val handle: SavedStateHandle,
    preselectBookId: Long?,
    initialText: String,
    /** Ort vorbelegt (Einstieg aus dem Editor: der offene Abschnitt). */
    initialPlace: IdeePlace = IdeePlace.Book,
) : ViewModel() {

    val books: StateFlow<List<BookEntity>> = content.observeBooks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _state = MutableStateFlow(
        IdeeCaptureState(
            text = handle[KEY_TEXT] ?: initialText,
            bookId = handle[KEY_BOOK] ?: preselectBookId,
            place = savedPlace() ?: initialPlace,
        )
    )
    val state: StateFlow<IdeeCaptureState> = _state.asStateFlow()

    private val dictation = DictationSession(
        recorder = recorder,
        silence = SilenceDetector(speechAmplitude = 2_500, maxSegmentMs = 60_000L, pollMs = 100L),
        scope = viewModelScope,
        target = { _state.value.bookId?.let { DictationTarget(it, _state.value.place.pageId) } },
        onText = { text -> setText(appendDictated(_state.value.text, text.trim())) },
        onRecordFailed = ::showError,
        onTranscribeFailed = ::showError,
    )
    val dictationState: StateFlow<DictationState> = dictation.state

    init {
        viewModelScope.launch { content.refreshBooks() } // still; offline genügt der Cache
        if (_state.value.bookId == null) {
            viewModelScope.launch {
                val last = settings.lastIdeaBookId()
                // Erste nicht-leere Buchliste abwarten (Kaltstart über Shortcut/Kachel).
                val list = content.observeBooks().first { it.isNotEmpty() }
                if (_state.value.bookId == null) {
                    val pick = last?.takeIf { id -> list.any { it.id == id } } ?: list.singleOrNull()?.id
                    _state.update { it.copy(bookId = pick) }
                }
            }
        }
    }

    fun setText(text: String) {
        handle[KEY_TEXT] = text
        _state.update { it.copy(text = text) }
    }

    fun selectBook(bookId: Long) {
        if (_state.value.bookId == bookId) return
        handle[KEY_BOOK] = bookId
        _state.update { it.copy(bookId = bookId) }
        // Ort gehört zum Buch — beim Wechsel zurück aufs ganze Buch.
        selectPlace(IdeePlace.Book)
    }

    fun selectPlace(place: IdeePlace) {
        handle[KEY_PLACE_KIND] = when (place) {
            IdeePlace.Book -> "book"
            is IdeePlace.Chapter -> "chapter"
            is IdeePlace.Page -> "page"
        }
        handle[KEY_PLACE_ID] = place.pageId ?: place.chapterId
        handle[KEY_PLACE_NAME] = (place as? IdeePlace.Page)?.name ?: (place as? IdeePlace.Chapter)?.name
        _state.update { it.copy(place = place) }
    }

    /** Zuletzt gewählter Ort; null = noch keiner gewählt. */
    private fun savedPlace(): IdeePlace? {
        val kind = handle.get<String>(KEY_PLACE_KIND) ?: return null
        val id = handle.get<Long>(KEY_PLACE_ID) ?: return IdeePlace.Book
        val name = handle.get<String>(KEY_PLACE_NAME).orEmpty()
        return if (kind == "page") IdeePlace.Page(id, name) else IdeePlace.Chapter(id, name)
    }

    fun save() {
        val s = _state.value
        val bookId = s.bookId ?: return
        if (s.saving || s.text.isBlank()) return
        dictation.cancel()
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            val r = ideen.create(bookId, s.text, s.place.pageId, s.place.chapterId)
            if (r !is CreateIdeaResult.Invalid) settings.setLastIdeaBookId(bookId)
            _state.update { it.copy(saving = false, result = r) }
        }
    }

    fun consumeResult() = _state.update { it.copy(result = null) }
    fun consumeMessage() = _state.update { it.copy(message = null) }

    private fun showError(e: Throwable) = _state.update { it.copy(message = e.toUiError()) }

    fun toggleDictation() = dictation.toggle()

    override fun onCleared() = dictation.cancel()

    companion object {
        private const val KEY_TEXT = "idee_text"
        private const val KEY_BOOK = "idee_book"
        private const val KEY_PLACE_KIND = "idee_place_kind"
        private const val KEY_PLACE_ID = "idee_place_id"
        private const val KEY_PLACE_NAME = "idee_place_name"

        /** Diktat an den bestehenden Text anhängen, durch ein Leerzeichen getrennt. */
        internal fun appendDictated(current: String, add: String): String = when {
            current.isBlank() -> add
            current.endsWith(" ") || current.endsWith("\n") -> current + add
            else -> "$current $add"
        }

        fun factory(
            locator: ServiceLocator,
            preselectBookId: Long?,
            initialText: String,
            initialPlace: IdeePlace = IdeePlace.Book,
        ): ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    IdeeCaptureViewModel(
                        locator.repository,
                        locator.ideenRepository,
                        locator.settings,
                        locator.dictationController(),
                        createSavedStateHandle(),
                        preselectBookId,
                        initialText,
                        initialPlace,
                    )
                }
            }
    }
}

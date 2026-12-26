package ch.schreibwerkstatt.mobile.data.repo

import ch.schreibwerkstatt.mobile.data.net.ContentApi
import ch.schreibwerkstatt.mobile.data.net.NetworkClient
import ch.schreibwerkstatt.mobile.data.net.dto.ChapterNodeDto
import ch.schreibwerkstatt.mobile.data.net.dto.CreateChapterRequest
import ch.schreibwerkstatt.mobile.data.net.dto.CreatePageRequest
import ch.schreibwerkstatt.mobile.data.net.dto.TreeDto
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import ch.schreibwerkstatt.mobile.data.resultOf
import java.util.Locale

/** Tagebuch-Bücher: den Eintrag eines Tages finden oder anlegen. Teil von [ContentRepository]. */
internal class DiaryEntries(
    private val net: NetworkClient,
    private val settings: SettingsStore,
) {
    /**
     * Liefert die Page-ID für den Tagebuch-Eintrag des Tages `dateIso`
     * (`YYYY-MM-DD`). Existiert bereits eine Seite mit diesem Datum, wird deren
     * ID zurückgegeben (keine Duplikate). Sonst wird die Seite serverseitig
     * angelegt — eingeordnet ins Jahr-Kapitel (`YYYY`) und, falls vorhanden,
     * ins passende Monats-Unterkapitel. Spiegelt die Logik des Web-Clients
     * (`public/js/book/diary-calendar.js`).
     *
     * **Online-only:** Das Anlegen braucht die vom Server vergebene ID; offline
     * schlägt der Aufruf fehl (kein Queuing). Editieren danach läuft normal
     * offline-fähig über [ContentRepository.savePage].
     */
    suspend fun createEntry(bookId: Long, dateIso: String): Result<Long> = resultOf {
        require(DIARY_DATE_RE.matches(dateIso)) { "Ungültiges Datum: $dateIso" }
        val api = net.content(settings.requireServerBaseUrl())
        val tree = api.tree(bookId)

        // Schon vorhanden? → bestehende Seite öffnen statt duplizieren.
        collectPages(tree).firstOrNull { diaryDateOf(it.name) == dateIso }?.let {
            return@resultOf it.id
        }

        val year = dateIso.substring(0, 4).toInt()
        val month = dateIso.substring(5, 7).toInt()
        val yearChapterId = ensureYearChapter(api, bookId, tree, year)
        val chapterId = resolveMonthChapter(api, bookId, tree, yearChapterId, year, month)

        val resp = api.createPage(
            CreatePageRequest(book_id = bookId, chapter_id = chapterId, name = dateIso, html = "<p></p>")
        )
        if (!resp.isSuccessful) error("createPage HTTP ${resp.code()}")
        resp.body()?.id ?: error("createPage lieferte keine ID")
    }

    /** Top-Level-Jahr-Kapitel `YYYY` finden oder anlegen; liefert dessen ID. */
    private suspend fun ensureYearChapter(
        api: ContentApi,
        bookId: Long,
        tree: TreeDto,
        year: Int,
    ): Long {
        val yearStr = year.toString()
        tree.chapters.firstOrNull { it.name == yearStr && it.parent_chapter_id == null }
            ?.let { return it.id }
        val resp = api.createChapter(
            CreateChapterRequest(book_id = bookId, name = yearStr, position = year)
        )
        if (!resp.isSuccessful) error("createChapter (Jahr) HTTP ${resp.code()}")
        return resp.body()?.id ?: error("createChapter (Jahr) lieferte keine ID")
    }

    /**
     * Kapitel-ID, in die der Eintrag gehört. Heuristik wie im Web:
     * - Jahr-Kapitel hat keine Unterkapitel → Jahr-Kapitel selbst.
     * - Unterkapitel da, aber keine monatsartigen → Jahr-Kapitel (fremdes Schema).
     * - Monatsartige Unterkapitel da, passender Monat dabei → dieses.
     * - Monatsartige da, Monat fehlt → neues Monats-Kapitel anlegen.
     */
    private suspend fun resolveMonthChapter(
        api: ContentApi,
        bookId: Long,
        tree: TreeDto,
        yearChapterId: Long,
        year: Int,
        month: Int,
    ): Long {
        val subs = yearChapterSubs(tree, yearChapterId)
        if (subs.isEmpty()) return yearChapterId

        val monthSubs = subs.mapNotNull { sub ->
            val m = parseMonthName(sub.name)
                ?: sub.position?.takeIf { it in 1..12 }
            m?.let { it to sub }
        }
        if (monthSubs.isEmpty()) return yearChapterId

        monthSubs.firstOrNull { it.first == month }?.let { return it.second.id }

        val names = if (Locale.getDefault().language == "en") MONTH_NAMES_EN else MONTH_NAMES_DE
        val resp = api.createChapter(
            CreateChapterRequest(
                book_id = bookId,
                name = "$year ${names[month - 1]}",
                position = month,
                parent_chapter_id = yearChapterId,
            )
        )
        if (!resp.isSuccessful) error("createChapter (Monat) HTTP ${resp.code()}")
        return resp.body()?.id ?: error("createChapter (Monat) lieferte keine ID")
    }

    /** Unterkapitel eines Kapitels — verschachtelte UND flache Tree-Form. */
    private fun yearChapterSubs(tree: TreeDto, parentId: Long): List<ChapterNodeDto> {
        val nested = collectChapters(tree).firstOrNull { it.id == parentId }?.subchapters.orEmpty()
        val flat = tree.chapters.filter { it.parent_chapter_id == parentId }
        return nested + flat
    }
}

// ── Tagebuch-Helfer (geteilt mit der Tree-/Kalender-UI) ──────────────────────

/** `buchtyp`-Wert für Tagebuch-Bücher (Server-Schema). */
const val BUCHTYP_TAGEBUCH = "tagebuch"

private val DIARY_DATE_RE = Regex("""\d{4}-\d{2}-\d{2}""")
private val DIARY_DATE_PREFIX_RE = Regex("""^(\d{4}-\d{2}-\d{2})\b""")

/** Extrahiert den ISO-Tag `YYYY-MM-DD` aus einem Seitennamen, sonst null. */
fun diaryDateOf(name: String?): String? =
    name?.let { DIARY_DATE_PREFIX_RE.find(it)?.groupValues?.get(1) }

private val MONTH_NAMES_DE = arrayOf(
    "Januar", "Februar", "März", "April", "Mai", "Juni",
    "Juli", "August", "September", "Oktober", "November", "Dezember",
)
private val MONTH_NAMES_EN = arrayOf(
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)

// DE/EN-Monatsname → 1-12, diakritika-tolerant. Spiegel zu diary-calendar.js.
private val MONTH_TOKENS = mapOf(
    "januar" to 1, "jan" to 1, "jaenner" to 1, "january" to 1,
    "februar" to 2, "feb" to 2, "february" to 2,
    "maerz" to 3, "marz" to 3, "mar" to 3, "mrz" to 3, "march" to 3,
    "april" to 4, "apr" to 4,
    "mai" to 5, "may" to 5,
    "juni" to 6, "jun" to 6, "june" to 6,
    "juli" to 7, "jul" to 7, "july" to 7,
    "august" to 8, "aug" to 8,
    "september" to 9, "sep" to 9, "sept" to 9,
    "oktober" to 10, "okt" to 10, "oct" to 10, "october" to 10,
    "november" to 11, "nov" to 11,
    "dezember" to 12, "dez" to 12, "december" to 12,
)

private val MONTH_SPLIT_RE = Regex("""[\s.,;:_\-/]+""")

private fun parseMonthName(token: String?): Int? {
    if (token.isNullOrBlank()) return null
    val norm = java.text.Normalizer.normalize(token.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("""\p{Mn}+"""), "")
    return norm.split(MONTH_SPLIT_RE).filter { it.isNotEmpty() }
        .firstNotNullOfOrNull { MONTH_TOKENS[it] }
}

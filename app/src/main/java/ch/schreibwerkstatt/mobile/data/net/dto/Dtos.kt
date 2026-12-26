package ch.schreibwerkstatt.mobile.data.net.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ── Bücher / Baum ───────────────────────────────────────────────────────────

@Serializable
data class BookDto(
    val id: Long,
    val name: String,
    val role: String? = null,
    val owner_email: String? = null,
    val buchtyp: String? = null,
)

@Serializable
data class TreeDto(
    val chapters: List<ChapterNodeDto> = emptyList(),
    val topPages: List<TreePageDto> = emptyList(),
)

@Serializable
data class ChapterNodeDto(
    val id: Long,
    val name: String,
    val position: Int? = null,
    val parent_chapter_id: Long? = null,
    /** Verschachtelte Unterkapitel (Server-Schlüssel `subchapters`, gleiche Shape). */
    val subchapters: List<ChapterNodeDto> = emptyList(),
    /** Manche Tree-Builder hängen Seiten direkt unter den Kapitelknoten. */
    val pages: List<TreePageDto> = emptyList(),
)

@Serializable
data class TreePageDto(
    val id: Long,
    val name: String,
    val chapter_id: Long? = null,
)

// ── Seiten ──────────────────────────────────────────────────────────────────

@Serializable
data class PageDto(
    val id: Long,
    val name: String? = null,
    val chapter_id: Long? = null,
    val html: String? = null,
    val updated_at: String? = null,
    /**
     * `save_id` des letzten Writes (GET) bzw. des bestätigten (PUT); null, wenn der
     * letzte Write keine Kennung trug (anderes Gerät, Web, Job) oder der Server das
     * Feature nicht kennt.
     */
    val last_save_id: String? = null,
    /** PUT-Antwort: `"replay"` (Wiederholung, nichts geschrieben) / `"own"` (eigener Stand überschrieben). */
    val save_match: String? = null,
    /**
     * PUT-Antwort: true, wenn der Server einen Push mit veraltetem Stempel gegen seinen
     * Stand blockweise gemergt und geschrieben hat (nur mit `base_html`). [html] ist
     * dann der neue Stand, nicht das Gesendete.
     */
    val merged: Boolean? = null,
)

/**
 * Neue Seite anlegen (`POST content/pages`). Mindestens eines von `book_id`/
 * `chapter_id` muss gesetzt sein; `name` ist Pflicht. Für Tagebuch-Einträge ist
 * `name` der ISO-Tag `YYYY-MM-DD`. Antwort = [PageDto] (Extra-Felder ignoriert).
 */
@Serializable
data class CreatePageRequest(
    val book_id: Long? = null,
    val chapter_id: Long? = null,
    val name: String,
    val html: String? = null,
)

/**
 * Neues Kapitel anlegen (`POST content/chapters`). `book_id` + `name` Pflicht;
 * `parent_chapter_id` für verschachtelte (Monats-)Kapitel, `position` für die
 * Sortierung (Jahr = Jahrzahl, Monat = 1–12). Antwort = [ChapterNodeDto].
 */
@Serializable
data class CreateChapterRequest(
    val book_id: Long,
    val name: String,
    val position: Int? = null,
    val parent_chapter_id: Long? = null,
)

@Serializable
data class SavePageRequest(
    val html: String,
    val device_id: String,
    val source: String = "main",
    /**
     * Optimistic-Concurrency-Guard: zuletzt bekannter Server-`updated_at`, auf dem
     * dieser Edit basiert. Stimmt der DB-Stand nicht überein → Server liefert 409
     * PAGE_CONFLICT statt last-write-wins. null = kein Guard (z.B. unbekannte Basis).
     */
    val expected_updated_at: String? = null,
    /** Kennung dieses Writes (UUID v4); eine Wiederholung trägt dieselbe. */
    val save_id: String? = null,
    /**
     * Kennungen früherer unbeantworteter Writes derselben Queue für diesen Abschnitt seit
     * [expected_updated_at], älteste zuerst, höchstens 16. Stimmt der Server-`last_save_id`
     * mit einer überein, ist ein veralteter Stempel kein Konflikt (`save_match: "own"`).
     */
    val own_save_ids: List<String>? = null,
    /**
     * HTML des Server-Stands, auf dem dieser Edit aufbaut (gehört zu
     * [expected_updated_at]). Ist der Stempel veraltet, mergt der Server damit selbst
     * blockweise: kollisionsfrei → 200 `merged: true`, echte Kollision → 409 mit
     * `merge_conflicts`. null = kein Merge, 409 wie ohne.
     */
    val base_html: String? = null,
)

/** 409 PAGE_CONFLICT-Body. */
@Serializable
data class PageConflictDto(
    val error_code: String? = null,
    val server_updated_at: String? = null,
    val server_editor_email: String? = null,
    val server_editor_name: String? = null,
    /** Der fremde Stand stammt vom selben Konto (eigenes Zweitgerät). */
    val server_is_self: Boolean? = null,
    /** Gerätename des Schreibers, nur bei eigenen Geräten gesetzt. */
    val server_editor_device: String? = null,
    /** Nur nach `base_html`: `data-bid` der Blöcke, die beide Seiten verschieden geändert haben. */
    val merge_conflicts: List<String>? = null,
)

/** 423 PAGE_LOCKED-Body. */
@Serializable
data class PageLockedDto(
    val error_code: String? = null,
    val locked_by_email: String? = null,
    val expires_at: String? = null,
)

// ── Seiten-Versionen (Revisions) ─────────────────────────────────────────────

/**
 * Eine gespeicherte Seitenversion. In der Listen-Antik kommt sie ohne
 * `body_html` (nur Metadaten); im Detail-Abruf ist `body_html` gesetzt.
 */
@Serializable
data class RevisionDto(
    val id: Long,
    val page_id: Long? = null,
    val book_id: Long? = null,
    val chars: Int? = null,
    val words: Int? = null,
    val tok: Int? = null,
    /** Herkunft der Version (`focus`/`main`/`chat-apply`/`macapp`/…). */
    val source: String? = null,
    val user_email: String? = null,
    /** Browser-/OS-Kennung bzw. nativer Client-Label. */
    val client: String? = null,
    val created_at: String? = null,
    val summary: String? = null,
    /** Angeheftet (0/1, ab Vertrag api 2): die Retention löscht sie nie. */
    val pinned: Int? = null,
    /** Name einer angehefteten Revision (ab api 2), sonst null. */
    val label: String? = null,
    /** Voller HTML-Stand – nur in der Detail-Antwort gesetzt. */
    val body_html: String? = null,
)

@Serializable
data class RevisionListResponse(
    val revisions: List<RevisionDto> = emptyList(),
)

@Serializable
data class RevisionDetailResponse(
    val revision: RevisionDto? = null,
    /** Meta der unmittelbaren Vorgängerin (api ≥ 2, ohne `body_html`), null bei der ältesten. */
    val prev: RevisionDto? = null,
)

/**
 * Zurücksetzen auf eine Revision (`…/restore`, ab api 17). Ist [expected_updated_at]
 * veraltet, antwortet der Server `409 PAGE_CONFLICT` ([PageConflictDto]) und schreibt
 * nichts; ohne Stempel überschreibt er.
 */
@Serializable
data class RestoreRequest(
    val expected_updated_at: String? = null,
)

/** Antwort auf das Zurücksetzen (`…/restore`). */
@Serializable
data class RestoreResponse(
    val ok: Boolean = false,
    val restored_from: Long? = null,
)

// ── Delta-Sync ──────────────────────────────────────────────────────────────

@Serializable
data class SyncResponse(
    val now: String,
    val pages: List<SyncPageDto> = emptyList(),
    val has_more: Boolean = false,
    val cursor: SyncCursorDto? = null,
    /** Seit `since` gelöschte Seiten (leer beim Voll-Pull ohne `since`). */
    val deleted: List<SyncDeletedDto> = emptyList(),
    /** `deleted` ist gedeckelt → vollständiger Abgleich nur über `…/tree`. */
    val deleted_has_more: Boolean = false,
)

@Serializable
data class SyncDeletedDto(
    val page_id: Long,
    val page_name: String? = null,
    val deleted_at: String? = null,
)

@Serializable
data class SyncPageDto(
    val page_id: Long,
    val page_name: String? = null,
    val chapter_id: Long? = null,
    val updated_at: String? = null,
    val html: String? = null,
)

@Serializable
data class SyncCursorDto(
    val since: String? = null,
    val since_id: Long? = null,
)

// ── Recherche (buchweites Wissensboard, `routes/research.js`) ─────────────────

/** Eine URL eines Recherche-Items. `url_id` nur in Server-Antworten gesetzt. */
@Serializable
data class ResearchUrlDto(
    val url_id: Long? = null,
    val url: String,
    val label: String = "",
)

/**
 * Ein Recherche-Schnipsel. `pinned`/`archived` kommen als 0/1-Integer aus SQLite
 * (nicht als JSON-Boolean) → bewusst `Int`. Bild-/Dokument-Blobs werden hier nur
 * als `has_image`/`has_doc`-Flags reflektiert.
 *
 * **Zwei Antwortformen:** `GET research?view=board` liefert die volle Form. Ohne `view`
 * (Token ohne `content:write`, Server vor api 8) bekommt ein Device-Token die reduzierte
 * Client-Form (`ResearchClientItem`: `id, kind, title, source, created_at, updated_at,
 * body_snippet, urls`) — `body`, `pinned`, `tags`, `has_*` fehlen dort und stehen auf
 * ihren Defaults. Anzeigen darum über [displayBody], das auf [body_snippet] zurückfällt.
 * Die Antworten von `POST research` (und Upload/Scrape) tragen die volle Form.
 */
@Serializable
data class ResearchItemDto(
    val id: Long,
    val book_id: Long? = null,
    val kind: String = "note",
    val title: String? = null,
    val body: String? = null,
    val source: String? = null,
    val pinned: Int = 0,
    val archived: Int = 0,
    val created_at: String? = null,
    val updated_at: String? = null,
    val tags: List<String> = emptyList(),
    val urls: List<ResearchUrlDto> = emptyList(),
    val has_image: Boolean = false,
    val has_doc: Boolean = false,
    val doc_name: String? = null,
    /** Nur Client-Form: auf 200 Zeichen normalisierter Anriss von `body`. */
    val body_snippet: String? = null,
) {
    /** Voller Text, sonst der Anriss der Client-Form; null, wenn beides leer ist. */
    val displayBody: String?
        get() = body?.takeIf { it.isNotBlank() } ?: body_snippet?.takeIf { it.isNotBlank() }
}

/**
 * Neues Recherche-Item anlegen (`POST research`). `book_id` Pflicht; mindestens
 * eines von `title`/`body`/http(s)-`urls` muss gesetzt sein (sonst 400 `EMPTY`).
 * Für einen geteilten Link: `kind="link"`, URL in [urls], geteilter Titel/Text in
 * [title]/[body]. Antwort = [ResearchItemDto].
 */
@Serializable
data class CreateResearchRequest(
    val book_id: Long,
    /**
     * Bewusst ohne Default: [ApiJson] schreibt Default-Werte nicht (`encodeDefaults`
     * aus), ein `kind = "link"` als Default ginge nie raus und der Server legte eine
     * Notiz an.
     */
    val kind: String,
    val title: String? = null,
    val body: String? = null,
    val source: String? = null,
    val urls: List<ResearchUrlDto> = emptyList(),
    val tags: List<String> = emptyList(),
    /**
     * Übersteuert `409 DUPLICATE_URL` (zwei Zitate aus derselben Seite sind zwei
     * Fundstücke). Nur nach Rückfrage gesetzt; null geht nicht raus.
     */
    val allow_duplicate: Boolean? = null,
)

/** `POST research/{id}/scrape`: Titel/Text/Herkunft eines Links serverseitig nachladen. */
@Serializable
data class ResearchScrapeRequest(
    /** true = belegte Felder ersetzen; die App füllt nur Leeres. */
    val overwrite: Boolean? = null,
)

/** Antwort von `POST research/{id}/scrape`. */
@Serializable
data class ResearchScrapeResponse(
    val item: ResearchItemDto? = null,
    val filled: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    val truncated: Boolean = false,
)

// ── /config (nur STT-/LanguageTool-relevanter Teil + Vertragsversion) ──────────

@Serializable
data class ConfigDto(
    val stt: SttConfigDto? = null,
    val languagetool: LanguageToolConfigDto? = null,
    /** Vertragsstand des Servers (`contract/version.json`); null = Server älter als api 1. */
    val clientContract: ClientContractDto? = null,
    /** Konto, zu dem das Token gehört (zugesagt ab api 20). */
    val user: ConfigUserDto? = null,
)

@Serializable
data class ConfigUserDto(val email: String? = null)

/** `api` = REST-Revision (Feature-Erkennung per `api >= n`), `editorApi` = Bundle-Major. */
@Serializable
data class ClientContractDto(
    val api: Int = 0,
    val editorApi: Int = 0,
)

/**
 * LanguageTool-Verfügbarkeit (`routes/proxies.js`). Der Server exponiert bewusst
 * nur das Existenz-Flag + die Tipp-Pause — die LT-URL verlässt ihn nie.
 */
@Serializable
data class LanguageToolConfigDto(
    val enabled: Boolean = false,
    val debounceMs: Long = 1500,
)

@Serializable
data class SttConfigDto(
    val enabled: Boolean = false,
    val provider: String? = null,
    val vad: SttVadDto? = null,
)

@Serializable
data class SttVadDto(
    val silenceMs: Long = 800,
    val threshold: Double = 0.015,
    val maxSegmentS: Int = 30,
)

// ── STT ─────────────────────────────────────────────────────────────────────

@Serializable
data class TranscribeResponse(
    val text: String = "",
    /**
     * Whisper-Konfidenz (api ≥ 5): true = unsicher, ob Sprache vorlag (Geisterphrase
     * aus Stille), false = sicher erkannte Sprache, null = Backend ohne Konfidenz.
     */
    val uncertain: Boolean? = null,
)

// ── Editor-Bundle ───────────────────────────────────────────────────────────

/** `bundle-manifest.json` im Bundle-ZIP (nur die Felder, die die App liest). */
@Serializable
data class BundleManifestDto(
    /** Major des Bundles; null = Bundle älter als der Vertrag (gilt als 1). */
    val editorApi: Int? = null,
    val cssFiles: List<String> = emptyList(),
)

/** Generischer Fehler-Body ({ error_code } oder { error }). */
@Serializable
data class ApiErrorDto(
    val error_code: String? = null,
    val error: String? = null,
    /** String oder Objekt (z.B. `INSUFFICIENT_ROLE` → `{ actual, required }`). */
    val detail: kotlinx.serialization.json.JsonElement? = null,
    /** `409 DUPLICATE_URL`: Id des bestehenden Fundstücks. */
    val existing_id: Long? = null,
    /** Platzhalter der Meldung (z.B. `DUPLICATE_URL` → `{ existing_id, title }`). */
    val params: kotlinx.serialization.json.JsonObject? = null,
) {
    val code: String? get() = error_code ?: error
}

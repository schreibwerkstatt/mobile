package ch.schreibwerkstatt.mobile.data.repo

import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.db.BookEntity
import ch.schreibwerkstatt.mobile.data.db.PageContentHit
import ch.schreibwerkstatt.mobile.data.db.PageEntity
import ch.schreibwerkstatt.mobile.data.db.PageSummary
import ch.schreibwerkstatt.mobile.data.db.PendingWriteEntity
import ch.schreibwerkstatt.mobile.data.db.RejectedWrite
import ch.schreibwerkstatt.mobile.data.db.TreeCacheEntity
import ch.schreibwerkstatt.mobile.data.net.ApiException
import ch.schreibwerkstatt.mobile.data.net.ApiJson
import ch.schreibwerkstatt.mobile.data.net.DevicePingRequest
import ch.schreibwerkstatt.mobile.data.net.NetworkClient
import ch.schreibwerkstatt.mobile.data.net.WritingTimeRequest
import ch.schreibwerkstatt.mobile.data.net.isTransientStatus
import ch.schreibwerkstatt.mobile.data.resultOf
import ch.schreibwerkstatt.mobile.data.net.dto.ApiErrorDto
import ch.schreibwerkstatt.mobile.data.net.dto.BookDto
import ch.schreibwerkstatt.mobile.data.net.dto.ChapterNodeDto
import ch.schreibwerkstatt.mobile.data.net.dto.CreateChapterRequest
import ch.schreibwerkstatt.mobile.data.net.dto.CreatePageRequest
import ch.schreibwerkstatt.mobile.data.net.dto.PageConflictDto
import ch.schreibwerkstatt.mobile.data.net.dto.PageDto
import ch.schreibwerkstatt.mobile.data.net.dto.PageLockedDto
import ch.schreibwerkstatt.mobile.data.net.dto.RevisionDto
import ch.schreibwerkstatt.mobile.data.net.dto.SavePageRequest
import ch.schreibwerkstatt.mobile.data.net.dto.TreeDto
import ch.schreibwerkstatt.mobile.data.net.dto.TreePageDto
import java.util.Locale
import androidx.room.withTransaction
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ResponseBody
import kotlin.coroutines.cancellation.CancellationException
import retrofit2.Response

/**
 * Zentrale Schreib-/Lese-Schicht. Native Navigation UND der WebView-Editor
 * laufen hierüber (NICHT direkt gegen den Server) — so teilen sie denselben
 * Room-Cache. Online-Flush + Delta-Pull stecken im [SyncEngine].
 */
class ContentRepository(
    private val db: AppDatabase,
    private val net: NetworkClient,
    private val settings: SettingsStore,
) {
    private suspend fun baseUrl(): String =
        settings.serverBaseUrlOnce() ?: error("Keine Server-URL konfiguriert")

    private val sync by lazy { SyncEngine(db, net, settings, isOpenInEditor = ::isOpenInEditor) }

    /**
     * Abschnitte, die gerade ein Editor zeigt (Zähler: derselbe Abschnitt kann im
     * Backstack mehrfach offen sein). Der Delta-Pull lässt sie aus, ihren Server-Stand
     * holt [serverUpdateForEditor] und übernimmt erst [adoptServerPage], wenn der
     * Editor ihn eingespielt hat — die Basis eines Saves bleibt so der Stand, den der
     * Editor zeigt.
     */
    private val openInEditor = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    fun editorOpened(pageId: Long) { openInEditor.merge(pageId, 1, Int::plus) }

    fun editorClosed(pageId: Long) {
        openInEditor.computeIfPresent(pageId) { _, n -> if (n > 1) n - 1 else null }
    }

    private fun isOpenInEditor(pageId: Long): Boolean = openInEditor.containsKey(pageId)

    /**
     * Serialisiert alle Server-gerichteten Sync-Operationen (Push-Flush + Delta-Pull)
     * gegeneinander. Ohne das können Editor-Save, Connectivity-Auto-Flush, manueller
     * Voll-Sync und der stündliche Worker denselben Pending-Write gleichzeitig flushen
     * (Doppel-PUT) bzw. ein Pull eine gerade lokal dirty gewordene Seite überschreiben.
     * Die rein lokale Persistenz eines Saves läuft bewusst NICHT unter diesem Lock,
     * damit ein Save nie hinter einem laufenden Netzwerk-Pull warten muss.
     */
    private val syncMutex = Mutex()

    // ── Bücher ───────────────────────────────────────────────────────────────

    fun observeBooks(): Flow<List<BookEntity>> = db.bookDao().observeAll()

    suspend fun refreshBooks(): Result<Unit> = resultOf {
        val books = net.content(baseUrl()).books()
        db.bookDao().upsertAll(books.map { it.toEntity() })
        // Leere Antwort NICHT als „alles gelöscht" interpretieren: `deleteMissing(emptyList)`
        // würde zu `DELETE … WHERE id NOT IN ()` = immer wahr → gesamter Buch-Cache weg.
        // Ein 200-mit-leerem-Body (Serverfehler/Scope-Problem) darf den Cache nicht leeren.
        if (books.isNotEmpty()) {
            db.bookDao().deleteMissing(books.map { it.id })
            db.treeCacheDao().deleteMissing(books.map { it.id })
        }
    }

    /** Gliederung vom Server; jede erfolgreiche Antwort landet für [cachedTree] in `tree_cache`. */
    suspend fun tree(bookId: Long): Result<TreeDto> = resultOf {
        net.content(baseUrl()).tree(bookId).also { tree ->
            // Cache-Schreibfehler machen den erfolgreichen Abruf nicht kaputt.
            resultOf {
                db.treeCacheDao().upsert(
                    TreeCacheEntity(
                        bookId = bookId,
                        json = ApiJson.encodeToString(TreeDto.serializer(), tree),
                        fetchedAt = System.currentTimeMillis(),
                    )
                )
            }
        }
    }

    /** Zuletzt erfolgreich geladene Gliederung (offline). null = nie geladen oder unlesbar. */
    suspend fun cachedTree(bookId: Long): TreeDto? {
        val row = db.treeCacheDao().byBook(bookId) ?: return null
        return runCatching { ApiJson.decodeFromString(TreeDto.serializer(), row.json) }.getOrNull()
    }

    /** Buch-Metadaten aus dem lokalen Cache (u.a. `buchtyp`). */
    suspend fun bookById(bookId: Long): BookEntity? = db.bookDao().byId(bookId)

    // ── Tagebuch: Eintrag für ein Datum anlegen/öffnen ────────────────────────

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
     * offline-fähig über [savePage].
     */
    suspend fun createDiaryEntry(bookId: Long, dateIso: String): Result<Long> = resultOf {
        require(DIARY_DATE_RE.matches(dateIso)) { "Ungültiges Datum: $dateIso" }
        val api = net.content(baseUrl())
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
        api: ch.schreibwerkstatt.mobile.data.net.ContentApi,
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
        api: ch.schreibwerkstatt.mobile.data.net.ContentApi,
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

    // ── Seiten ─────────────────────────────────────────────────────────────

    fun observePages(bookId: Long): Flow<List<PageSummary>> =
        db.pageDao().observeForBook(bookId).distinctUntilChanged()

    /**
     * Lokale Volltextsuche im **Inhalt** der Seiten eines Buchs (Room-FTS über den
     * gestrippten Klartext). Deckt die Seiten ab, die der Delta-Pull bereits gecacht
     * hat — beim Betreten des Baums wird das ganze Buch gepullt, also typischerweise
     * vollständig. Leere/zeichenlose Query → keine Treffer.
     */
    suspend fun searchPageContent(bookId: Long, query: String): List<PageContentHit> {
        val match = toFtsMatch(query) ?: return emptyList()
        return db.pageDao().searchContent(bookId, match)
    }

    /**
     * Roh-Eingabe → FTS4-MATCH-Query: in Tokens zerlegen, Nicht-Alphanumerisches
     * (auch FTS-Sonderzeichen) entfernen und je Token Präfix-Match (`token*`)
     * UND-verknüpfen. Liefert null, wenn nichts Durchsuchbares übrig bleibt.
     */
    private fun toFtsMatch(raw: String): String? {
        val tokens = raw.trim().split(WHITESPACE_RE)
            .map { token -> token.filter(Char::isLetterOrDigit) }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" ") { "$it*" }
    }

    /**
     * Seite für den Editor laden. Reihenfolge:
     * 1. **Lokal-dirty** → immer der Cache: der Pending-Write hat Vorrang und darf
     *    nie mit Server-Stand überschrieben werden (siehe Offline-first-Regel).
     * 2. Sonst **best effort den frischen Server-Stand** holen und den Cache
     *    aktualisieren. So sieht der Editor beim Öffnen den aktuellen Inhalt –
     *    wichtig für Tagebuch-Einträge, die oft auch im Web bearbeitet werden und
     *    deren bereits gecachte (nicht-dirty) Seite sonst veraltet angezeigt würde.
     * 3. Schlägt der Server-Abruf fehl (offline / Serverfehler) → auf den Cache
     *    zurückfallen, damit das Öffnen offline weiterhin funktioniert.
     * 4. Liegt ein Cache vor, bekommt der Server höchstens [LOAD_PAGE_NETWORK_BUDGET_MS]:
     *    In einem Netz, das „verbunden" meldet, aber nichts durchlässt (Funkloch,
     *    Captive-Portal), liefe der Abruf sonst in die OkHttp-Timeouts (15 s Connect,
     *    45 s Read), und der Editor bliebe so lange leer. Der Cache-Stand ist in sich
     *    stimmig (`html`/`baseHtml`/`updatedAt`); einen neueren Server-Stand spielt der
     *    offene Editor über `pullIntoEditor` nach, sonst mergt der nächste Save.
     */
    suspend fun loadPage(pageId: Long, bookId: Long): Result<PageEntity> = resultOf {
        val cached = db.pageDao().byId(pageId)
        if (cached != null && cached.dirty) return@resultOf cached
        // Basis-URL (DataStore) vor dem Budget auflösen: das Budget gilt nur dem Netz.
        val api = net.content(baseUrl())
        val fetch: suspend () -> PageDto = { api.page(pageId) }
        val dto = try {
            if (cached == null) fetch()
            else withTimeoutOrNull(LOAD_PAGE_NETWORK_BUDGET_MS) { fetch() }
                ?: return@resultOf cached
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cached ?: throw e
            return@resultOf cached
        }
        val entity = PageEntity(
            id = dto.id,
            bookId = bookId,
            chapterId = dto.chapter_id,
            name = dto.name,
            html = dto.html,
            plain = HtmlText.toPlain(dto.html),
            updatedAt = dto.updated_at,
            dirty = false,
            baseHtml = dto.html,
        )
        // Dirty-Recheck + Upsert atomar: während des Netzabrufs kann ein Save (z.B. der
        // Close-Save der vorherigen Editor-Instanz bei Rotation) die Seite dirty gemacht
        // haben — die darf nie mit Server-Stand überschrieben werden.
        db.withTransaction {
            val current = db.pageDao().byId(pageId)
            if (current != null && current.dirty) {
                current
            } else {
                db.pageDao().upsert(entity)
                entity
            }
        }
    }

    /**
     * Editor-Save: lokal persistieren, Pending-Write queuen, dann (best effort)
     * online flushen. Liefert das Resultat des Online-Versuchs.
     */
    suspend fun savePage(pageId: Long, bookId: Long, html: String): SaveResult =
        pushSave(queueSave(pageId, bookId, html))

    /**
     * Erster Teil eines Saves, rein lokal: Text in den Cache (dirty), Pending-Write in die
     * Queue. Danach kann der Text nicht mehr verloren gehen — die EditorBridge quittiert
     * dem Editor den Save darum hier und nicht erst nach [pushSave], das hinter einem
     * laufenden Pull oder in einem Netz-Timeout hängen kann. Liefert die `localId`.
     *
     * Atomar, damit nach einem Prozess-Tod/Cancel nie eine dirty-Seite OHNE zugehörigen
     * Pending-Write zurückbleibt (die sonst weder gepusht noch gepullt würde → eingefroren).
     */
    suspend fun queueSave(pageId: Long, bookId: Long, html: String): Long {
        val deviceId = settings.deviceId()
        return db.withTransaction {
            // Basis-Stand in derselben Transaktion VOR der lokalen Mutation lesen:
            // updateHtml lässt updatedAt unberührt, hier steht also der zuletzt
            // bestätigte Server-Stand. Geht als expected_updated_at mit, damit der Server
            // einen Fremd-Save als 409 erkennt. Bestätigt ein gerade laufender Flush
            // danach einen älteren Write, hebt er diese Basis nach (siehe flushOne).
            // Das Basis-HTML gehört zu diesem Stempel und geht als base_html mit.
            val base = db.pageDao().byId(pageId)
            val baseUpdatedAt = base?.updatedAt
            val baseHtml = base?.baseHtml
            db.pageDao().updateHtml(pageId, html, HtmlText.toPlain(html), dirty = true)
            // Ersetzt dieser Save einen noch ausstehenden Write, erbt er dessen Kennungen:
            // War der schon unterwegs und die Antwort ging verloren, steht sein Stand
            // vielleicht schon am Server — der Flush darf dann nicht gegen sich selbst 409en.
            // Gilt für jeden Status: auch ein gesperrter/abgelehnter Write kann erneut
            // rausgegangen sein. Der neue Stand ersetzt sie alle — eine liegen gebliebene
            // Zeile meldete sonst einen Zustand, den es nicht mehr gibt.
            val ownSaveIds = db.pendingWriteDao().latestForPage(pageId)
                ?.saveIdsForSuccessor().orEmpty()
            db.pendingWriteDao().deleteAllForPage(pageId)
            db.pendingWriteDao().insert(
                PendingWriteEntity(
                    pageId = pageId,
                    bookId = bookId,
                    html = html,
                    deviceId = deviceId,
                    createdAt = nowMillis(),
                    baseUpdatedAt = baseUpdatedAt,
                    ownSaveIds = ownSaveIds,
                    baseHtml = baseHtml,
                )
            )
        }
    }

    /** Zweiter Teil: Online-Versuch für [localId], serialisiert gegen andere Flushes/Pulls. */
    suspend fun pushSave(localId: Long): SaveResult = syncMutex.withLock {
        try {
            flushOne(localId)
        } catch (e: AuthLostException) {
            SaveResult.Queued   // bleibt pending, wird nach dem Neu-Koppeln geflusht
        }
    }

    /**
     * Einzelnen Pending-Write gegen den Server schicken. Lock-freie Kern-Primitive —
     * der Aufrufer hält bereits [syncMutex] (savePage / flushPending / resolve*).
     *
     * Der Write wird erst HIER (unter dem Lock) frisch aus der Queue gelesen: Ein
     * Snapshot von vor dem Lock könnte inzwischen von einem neueren Save ersetzt oder
     * von einem vorherigen Flush umbasiert worden sein. Ist er weg, wurde er überholt —
     * der neuere Write meldet sein eigenes Resultat.
     *
     * Save-Kennung: `sentAt` wird in derselben Transaktion wie das Lesen gesetzt, BEVOR
     * der Request rausgeht — ein gleichzeitiger [savePage] sieht den Write damit
     * entweder noch ungesendet (und löscht ihn, bevor er rausgeht) oder als gesendet
     * (und erbt seine `saveId`). Ein Retry schickt dieselbe `saveId`.
     *
     * Basis-HTML: Wo ein `expected_updated_at` mitgeht, geht auch das HTML dieser Basis
     * als `base_html` mit. Bei veraltetem Stempel mergt der Server dann selbst blockweise
     * (`200 merged: true`) und lehnt nur bei echter Block-Kollision mit 409 ab.
     *
     * @param forceBase überschreibt `expected_updated_at` (bewusstes Überschreiben
     *   des Server-Stands bei „lokal gewinnt", Umbasieren im 409-Sicherheitsnetz).
     * @param forceBaseHtml das HTML zu [forceBase] (`base_html`); nur mit [forceBase].
     * @param verifyConflict bei 409 erst den Server-Stand prüfen (Sicherheitsnetz,
     *   siehe [isOwnServerState]); false beim daraus folgenden Neu-Senden.
     * @throws AuthLostException bei 401 — der Write bleibt `pending`.
     */
    private suspend fun flushOne(
        localId: Long,
        forceBase: String? = null,
        forceBaseHtml: String? = null,
        verifyConflict: Boolean = true,
    ): SaveResult {
        val w = db.withTransaction {
            db.pendingWriteDao().byId(localId)?.also {
                if (it.sentAt == null) db.pendingWriteDao().markSent(localId, nowMillis())
            }
        } ?: return SaveResult.Superseded
        val pageId = w.pageId
        val api = try {
            net.content(baseUrl())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SaveResult.Queued
        }
        val expected = forceBase ?: w.baseUpdatedAt
        val baseHtml = if (forceBase != null) forceBaseHtml else w.baseHtml
        val resp: Response<ch.schreibwerkstatt.mobile.data.net.dto.PageDto> = try {
            api.savePage(
                pageId,
                SavePageRequest(
                    html = w.html,
                    device_id = w.deviceId,
                    expected_updated_at = expected,
                    save_id = w.saveId,
                    own_save_ids = w.ownSaveIds.takeLast(PendingWriteEntity.MAX_OWN_SAVE_IDS),
                    // Ohne Stempel prüft der Server nichts, eine Basis wäre bedeutungslos.
                    base_html = baseHtml?.takeIf { expected != null },
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Offline/Timeout: bleibt in der Queue, saveId + sentAt bleiben — die Antwort
            // kann verloren sein, obwohl der Server geschrieben hat.
            return SaveResult.Queued
        }
        return when {
            // 2xx inkl. save_match "own"/"replay": bestätigt, Basis = updated_at der Antwort.
            resp.isSuccessful -> {
                val dto = resp.body()
                val serverHtml = dto?.html ?: w.html
                // Server-Merge (`merged: true`): Die Antwort ist ein NEUER Stand, der fremde
                // Änderungen enthält. Was danach lokal geschrieben wird (Editor, der den
                // gemergten Stand noch nicht zeigt, oder ein schon wartender neuerer Save),
                // baut aber auf dem Gesendeten auf. Darum bleibt die Basis das Gesendete mit
                // dem gesendeten, jetzt veralteten Stempel: Der nächste Push mergt damit
                // erneut auf dem Server und trägt die fremden Änderungen mit, statt sie mit
                // passendem Stempel still zu überschreiben. Ändert der Merge weder Text noch
                // Auszeichnung (nur Normalisierung), gilt die Antwort wie ein gewöhnlicher Erfolg. Ein
                // Replay, dessen Stand vom Gesendeten abweicht, ist ein gemergter Write, dessen
                // Antwort verloren ging (der Replay selbst trägt kein `merged`).
                val merged = (dto?.merged == true || dto?.save_match == "replay") && expected != null &&
                    !HtmlText.sameContent(serverHtml, w.html)
                val nextStamp = if (merged) expected else dto?.updated_at
                val nextBaseHtml = if (merged) w.html else serverHtml
                val applied = db.withTransaction {
                    db.pendingWriteDao().delete(localId)
                    // Von diesem Erfolg überholte conflict/locked/failed-Zeilen weg, sonst
                    // meldet openConflict beim Wiederöffnen einen längst erledigten Konflikt.
                    db.pendingWriteDao().deleteSettledForPage(pageId)
                    if (db.pendingWriteDao().pendingForPage(pageId) == null) {
                        db.pageDao().applyServerVersion(
                            pageId, serverHtml, HtmlText.toPlain(serverHtml), nextStamp, dto?.name, nextBaseHtml,
                        )
                        true
                    } else {
                        // Während des PUT kam ein neuerer lokaler Save dazu: Er baut auf
                        // diesem Write auf, also seine Basis auf den eben bestätigten
                        // Server-Stand heben (sonst 409 gegen den eigenen Save). Lokaler
                        // Inhalt und dirty bleiben — der neuere Write hat Vorrang. Nach
                        // einem Merge: Basis = das Gesendete (siehe oben), der Server mergt
                        // den neueren Write dann gegen den gemergten Stand.
                        db.pageDao().updateServerStamp(pageId, nextStamp, nextBaseHtml)
                        db.pendingWriteDao().rebasePending(pageId, nextStamp, nextBaseHtml)
                        false
                    }
                }
                db.pageDao().byId(pageId)?.let { SaveResult.Saved(it, merged = merged && applied) }
                    ?: SaveResult.Superseded
            }
            resp.code() == 401 -> {
                // Token ungültig (der AuthInterceptor hat es schon verworfen). NICHT als
                // failed parken — sonst würde der Write nach dem Neu-Koppeln nie mehr
                // versucht und die dirty-Seite fröre ein.
                throw AuthLostException()
            }
            resp.code() == 409 -> {
                val c = parseError(resp.errorBody(), PageConflictDto.serializer())
                if (verifyConflict) {
                    isOwnServerState(api, w)?.let { server ->
                        // Kein Konflikt: Der Server-Stand stammt von einem eigenen Write,
                        // dessen Antwort verloren ging. Auf seinen Stand umbasieren und
                        // neu senden.
                        db.pendingWriteDao().rebase(localId, server.updated_at, server.html)
                        return flushOne(
                            localId, forceBase = server.updated_at, forceBaseHtml = server.html,
                            verifyConflict = false,
                        )
                    }
                }
                db.pendingWriteDao().setRejected(
                    localId, PendingWriteEntity.STATUS_CONFLICT, c?.server_editor_name
                )
                SaveResult.Conflict(c?.server_updated_at, c?.server_editor_name)
            }
            resp.code() == 423 -> {
                val l = parseError(resp.errorBody(), PageLockedDto.serializer())
                db.pendingWriteDao().setRejected(
                    localId, PendingWriteEntity.STATUS_LOCKED, l?.locked_by_email
                )
                SaveResult.Locked(l?.locked_by_email, l?.expires_at)
            }
            isTransientStatus(resp.code()) -> {
                // Vorübergehend (408/429/5xx): pending LASSEN, damit der
                // nächste flushPending es erneut versucht. Als FAILED zu parken hiesse,
                // die dirty-Seite friert ein (Pull überspringt dirty, flushPending retryt
                // nur pending) — bis der Nutzer sie zufällig neu editiert.
                val e = parseError(resp.errorBody(), ApiErrorDto.serializer())
                db.pendingWriteDao().setStatus(
                    localId, PendingWriteEntity.STATUS_PENDING, e?.code ?: "HTTP ${resp.code()}"
                )
                SaveResult.Queued
            }
            else -> {
                // Dauerhafte Ablehnung (übrige 4xx): von selbst nicht wiederholen, als
                // failed parken — sichtbar in Editor, Sync-Streifen und Einstellungen.
                val code = parseError(resp.errorBody(), ApiErrorDto.serializer())?.code ?: "HTTP ${resp.code()}"
                db.pendingWriteDao().setRejected(localId, PendingWriteEntity.STATUS_FAILED, code)
                SaveResult.Rejected(code)
            }
        }
    }

    /**
     * 409-Sicherheitsnetz: Server-Stand frisch laden; stammt er laut `last_save_id`
     * von einem Write dieser Queue ([w] selbst oder einer seiner `ownSaveIds`), ist es
     * kein Konflikt. Liefert dann den Server-Stand als neue Basis, sonst null
     * (auch wenn der GET scheitert — dann bleibt es beim Konflikt).
     *
     * Verglichen wird NUR mit den Kennungen dieser Queue für diesen Abschnitt: Ein Treffer
     * auf eine fremde Kennung hiesse, den Stand eines anderen Geräts still zu überschreiben.
     */
    private suspend fun isOwnServerState(
        api: ch.schreibwerkstatt.mobile.data.net.ContentApi,
        w: PendingWriteEntity,
    ): ch.schreibwerkstatt.mobile.data.net.dto.PageDto? {
        val server = try {
            api.page(w.pageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        // Der Server liefert `last_save_id` immer kleingeschrieben; Kotlin erzeugt zwar
        // ohnehin kleine UUIDs, der Vergleich bleibt trotzdem schreibweisen-unabhängig.
        val last = server.last_save_id ?: return null
        val own = w.ownSaveIds + w.saveId
        return server.takeIf { own.any { it.equals(last, ignoreCase = true) } }
    }

    /**
     * Noch nicht aufgelöster Konflikt-Pending-Write der Seite (Status `conflict`),
     * sonst null. Der Editor macht damit beim Wiederöffnen einen beim letzten Save
     * aufgetretenen 409 erneut sichtbar — sonst bliebe die dirty-Seite stumm auf dem
     * lokalen Stand hängen (`loadPage` liefert dirty immer aus dem Cache, der
     * Sync-Pull überspringt dirty, und `flushPending` retryt nur `pending`).
     */
    suspend fun openConflict(pageId: Long): PendingWriteEntity? =
        db.pendingWriteDao().latestForPage(pageId)
            ?.takeIf { it.status == PendingWriteEntity.STATUS_CONFLICT }

    /**
     * Konflikt auflösen: Server-Version laden und lokal übernehmen (lokale
     * Änderung verwerfen). Für v1 die einfache „Server gewinnt"-Variante.
     */
    suspend fun resolveWithServerVersion(pageId: Long, bookId: Long): Result<PageEntity> = resultOf {
        syncMutex.withLock {
            val dto = net.content(baseUrl()).page(pageId)
            // Alle Pending-Writes der Seite verwerfen (auch verwaiste conflict/failed-Zeilen),
            // sonst maskiert eine liegen gebliebene Zeile den aufgelösten Konflikt.
            // Atomar mit dem Cache-Update: ein dazwischen fallender Save liesse sonst eine
            // dirty-Seite ohne Pending-Write zurück (eingefroren).
            applyServerVersionDiscardingQueue(pageId, dto.html, dto.updated_at, dto.name)
        }
    }

    private suspend fun applyServerVersionDiscardingQueue(
        pageId: Long, html: String?, updatedAt: String?, name: String?,
    ): PageEntity = db.withTransaction {
        db.pageDao().applyServerVersion(pageId, html, HtmlText.toPlain(html), updatedAt, name, html)
        db.pendingWriteDao().deleteAllForPage(pageId)
        db.pageDao().byId(pageId) ?: error("Seite $pageId nicht im Cache")
    }

    /**
     * Beide Konflikt-Fassungen als Klartext für die Vergleichsansicht: die lokale,
     * noch nicht durchgesetzte Änderung (aus dem dirty-Cache) und der aktuelle
     * Server-Stand (frisch geladen). Rein lesend — verändert weder Cache noch Queue.
     */
    suspend fun conflictPreview(pageId: Long): Result<ConflictPreview> = resultOf {
        val localHtml = db.pageDao().byId(pageId)?.html
        val serverHtml = net.content(baseUrl()).page(pageId).html
        ConflictPreview(
            local = HtmlText.toPlain(localHtml).orEmpty(),
            server = HtmlText.toPlain(serverHtml).orEmpty(),
        )
    }

    /**
     * Konflikt auflösen zugunsten der lokalen Fassung: den server­seitigen Stand
     * bewusst überschreiben. Dazu wird der aktuelle Server-`updated_at` als
     * `expected_updated_at` mitgeschickt, damit der erneute Save den 409-Guard
     * passiert. Erfolg ⇒ Pending-Write entfernt, Cache auf den (bestätigten)
     * Server-Stand gesetzt. Schlägt der Push fehl (offline/erneuter Fremd-Save),
     * bleibt der Konflikt-Pending-Write bestehen.
     */
    suspend fun resolveWithLocalVersion(pageId: Long, bookId: Long): Result<PageEntity> = resultOf {
        syncMutex.withLock {
            val pending = db.pendingWriteDao().latestForPage(pageId)
                ?: error("Kein lokaler Stand für Seite $pageId")
            val server = net.content(baseUrl()).page(pageId)
            when (val result = flushOne(
                pending.localId, forceBase = server.updated_at, forceBaseHtml = server.html,
            )) {
                is SaveResult.Saved -> result.page
                is SaveResult.Conflict -> error("Erneuter Konflikt beim Überschreiben")
                is SaveResult.Locked -> throw ApiException(423, null)
                is SaveResult.Rejected -> error("Abgelehnt: ${result.code}")
                // Ein neuer Save kam dazwischen und hat den Konflikt-Write ersetzt.
                SaveResult.Superseded -> error("Erneuter Konflikt beim Überschreiben")
                SaveResult.Queued -> throw java.io.IOException("Server nicht erreichbar")
            }
        }
    }

    // ── Seiten-Versionen (Revisions) ─────────────────────────────────────────

    /** Versionsliste einer Seite (Metadaten, ohne HTML-Body). */
    suspend fun pageRevisions(pageId: Long): Result<List<RevisionDto>> = resultOf {
        net.content(baseUrl()).revisions(pageId).revisions
    }

    /**
     * Eine einzelne Revision inkl. vollem `body_html` (für die Vorschau), dazu die Meta
     * ihrer unmittelbaren Vorgängerin (`prev`, ohne Body; null bei der ältesten).
     */
    suspend fun pageRevision(pageId: Long, revId: Long): Result<Pair<RevisionDto, RevisionDto?>> = resultOf {
        val resp = net.content(baseUrl()).revision(pageId, revId)
        val rev = resp.revision ?: error("Revision $revId nicht gefunden")
        rev to resp.prev
    }

    /**
     * Seite auf eine frühere Revision zurücksetzen. Der Server legt dabei eine neue
     * `main`-Revision an; danach holen wir den frischen Seitenstand und übernehmen ihn
     * in den lokalen Cache (und verwerfen evtl. Pending-Writes — „Server gewinnt").
     */
    suspend fun restoreRevision(pageId: Long, revId: Long, bookId: Long): Result<PageEntity> = resultOf {
        syncMutex.withLock {
            val api = net.content(baseUrl())
            val resp = api.restoreRevision(pageId, revId)
            if (!resp.isSuccessful) throw retrofit2.HttpException(resp)
            val dto = api.page(pageId)
            applyServerVersionDiscardingQueue(pageId, dto.html, dto.updated_at, dto.name)
        }
    }

    /**
     * Hat der Abschnitt lokale Änderungen, die noch nicht am Server sind (dirty oder
     * irgendein Queue-Eintrag, auch conflict/locked/failed)? Vor [restoreRevision]
     * abzufragen: das Wiederherstellen verwirft sie.
     */
    suspend fun hasUnsyncedChanges(pageId: Long): Boolean =
        db.pageDao().byId(pageId)?.dirty == true || db.pendingWriteDao().latestForPage(pageId) != null

    /**
     * Ausstehenden Write genau dieses Abschnitts jetzt flushen (vor dem Wiederherstellen
     * einer Revision, damit die lokalen Änderungen als eigene Revision am Server landen
     * statt verworfen zu werden). Liefert true, wenn danach nichts mehr ungesynct ist.
     * Konflikt/Lock/offline/401 ⇒ false; der Write bleibt dann, wie [flushOne] ihn parkt.
     */
    suspend fun flushPage(pageId: Long): Boolean {
        syncMutex.withLock {
            val w = db.pendingWriteDao().latestForPage(pageId)
            if (w != null && w.status in PendingWriteEntity.AUTO_RETRY) {
                try {
                    flushOne(w.localId)
                } catch (e: AuthLostException) {
                    return false
                }
            }
        }
        return !hasUnsyncedChanges(pageId)
    }

    // ── Server-Stand für den offenen Editor ──────────────────────────────────

    /**
     * Neuerer Server-Stand des im Editor offenen Abschnitts, oder null (unverändert,
     * lokal dirty, offline). Schreibt NICHTS in den Cache: übernommen wird erst per
     * [adoptServerPage], wenn der Editor den Stand tatsächlich eingespielt hat.
     * Unter [syncMutex], damit kein Flush dazwischenläuft; dirty wird nach dem
     * Abruf erneut geprüft (ein Save kann lokal persistiert haben).
     */
    suspend fun serverUpdateForEditor(pageId: Long, bookId: Long): PageEntity? = syncMutex.withLock {
        val cached = db.pageDao().byId(pageId) ?: return@withLock null
        if (cached.dirty) return@withLock null
        val dto = try {
            net.content(baseUrl()).page(pageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withLock null
        }
        val stamp = dto.updated_at ?: return@withLock null
        if (stamp == cached.updatedAt) return@withLock null
        if (db.pageDao().byId(pageId)?.dirty != false) return@withLock null
        PageEntity(
            id = dto.id,
            bookId = bookId,
            chapterId = dto.chapter_id ?: cached.chapterId,
            name = dto.name ?: cached.name,
            html = dto.html,
            plain = HtmlText.toPlain(dto.html),
            updatedAt = stamp,
            dirty = false,
            baseHtml = dto.html,
        )
    }

    /**
     * Der Editor hat [page] (aus [serverUpdateForEditor]) eingespielt: jetzt Cache und
     * Basis nachziehen. Ist der Abschnitt inzwischen dirty, bleibt alles — der
     * Pending-Write hat Vorrang und sein Push mergt auf dem Server.
     */
    suspend fun adoptServerPage(page: PageEntity): Boolean = db.withTransaction {
        if (db.pageDao().byId(page.id)?.dirty == true) return@withTransaction false
        db.pageDao().upsert(page)
        true
    }

    // ── Sync (Delegation) ────────────────────────────────────────────────────

    suspend fun syncBook(bookId: Long): Result<Unit> =
        syncMutex.withLock { sync.pullBook(bookId, ::baseUrl) }

    /**
     * Voll-Sync über alle bekannten Bücher (für den periodischen Background-Pull
     * und „Jetzt synchronisieren"): erst die Pending-Queue flushen (Push), dann die
     * Buchliste auffrischen und für jedes Buch den Delta-Pull fahren. Delta-Pull ist
     * dirty-sicher (siehe [SyncEngine]) — lokale Pending-Writes bleiben unangetastet.
     * Schlägt ein Buch fehl, läuft der Rest trotzdem; der erste Fehler wird am Ende
     * als `Result.failure` gemeldet (für WorkManager-Retry). [retryRejected] sendet auch
     * dauerhaft abgelehnte Writes nochmals (nur auf Wunsch des Nutzers).
     */
    suspend fun syncAllBooks(retryRejected: Boolean = false): Result<Unit> = resultOf {
        flushPending(retryRejected)
        refreshBooks().getOrThrow()
        var firstError: Throwable? = null
        for (book in db.bookDao().all()) {
            syncBook(book.id).onFailure { if (firstError == null) firstError = it }
        }
        firstError?.let { throw it }
    }

    /**
     * Wartende und gesperrte Writes senden, mit [retryRejected] auch abgelehnte. Ein 401
     * bricht den Lauf ab (Result.failure); die Writes bleiben pending.
     */
    suspend fun flushPending(retryRejected: Boolean = false): Result<Int> = syncMutex.withLock {
        val statuses = PendingWriteEntity.AUTO_RETRY +
            if (retryRejected) listOf(PendingWriteEntity.STATUS_FAILED) else emptyList()
        sync.flushPending(statuses) { localId -> flushOne(localId) }
    }

    /** Anzahl Abschnitte, deren Änderung noch von selbst gesendet wird (wartend oder gesperrt). */
    fun observePendingCount(): Flow<Int> =
        db.pendingWriteDao().observeCount(PendingWriteEntity.AUTO_RETRY).distinctUntilChanged()

    /** Vom Server dauerhaft abgelehnte Änderungen — warten auf den Nutzer. */
    fun observeRejected(): Flow<List<RejectedWrite>> =
        db.pendingWriteDao().observeRejected().distinctUntilChanged()

    /** Eine abgelehnte Änderung erneut senden. */
    suspend fun retryRejected(localId: Long): SaveResult = pushSave(localId)

    /**
     * Eine abgelehnte Änderung aufgeben: Der Abschnitt zeigt wieder den Stand, auf dem sie
     * aufbaute; ohne bekannte Basis oder wenn es ihn am Server nicht mehr gibt, fällt er
     * aus dem Cache. Nichts tun, wenn die Zeile inzwischen zugestellt oder ersetzt ist.
     */
    suspend fun discardRejected(localId: Long) = syncMutex.withLock {
        db.withTransaction {
            val w = db.pendingWriteDao().byId(localId) ?: return@withTransaction
            if (w.status != PendingWriteEntity.STATUS_FAILED) return@withTransaction
            val page = db.pageDao().byId(w.pageId)
            db.pendingWriteDao().deleteAllForPage(w.pageId)
            val base = page?.baseHtml
            if (base == null || w.note in GONE_CODES) {
                db.pageDao().delete(w.pageId)
            } else {
                db.pageDao().applyServerVersion(
                    w.pageId, base, HtmlText.toPlain(base), page.updatedAt, page.name, base,
                )
            }
        }
    }

    /**
     * Alles, was dieses Gerät noch nicht zum Server gebracht hat (jeder Status): Abschnitte,
     * neue Ideen, Ideen-Änderungen und Recherche-Fundstücke — [clearLocalData] löscht sie.
     */
    suspend fun unsyncedCount(): Int =
        db.pendingWriteDao().countPages() + db.pendingIdeaDao().countAll() +
            db.pendingIdeaChangeDao().countAll() + db.researchOutboxDao().countAll()

    /**
     * Lokalen Cache samt Queues und Sync-Cursorn leeren — beim Koppeln mit einem
     * ANDEREN Server: IDs sind serverlokal, die alten Queues würden sonst fremde IDs
     * gegen den neuen Server senden. Die Bildkopien der Recherche-Queue gehen mit.
     */
    suspend fun clearLocalData() = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            val images = db.researchOutboxDao().imagePaths()
            db.clearAllTables()
            images.forEach { java.io.File(it).delete() }
        }
    }

    suspend fun devicePing(bookId: Long, pageId: Long?) = resultOf {
        net.content(baseUrl()).devicePing(
            bookId, DevicePingRequest(device_id = settings.deviceId(), page_id = pageId)
        )
    }

    /**
     * Schreibzeit-Heartbeat (best effort): meldet die seit dem letzten Ping
     * vergangenen Delta-Sekunden. Der Server addiert sie pro (User, Buch, Tag)
     * auf; die App speichert nichts davon. Fehler/Offline werden geschluckt.
     */
    suspend fun writingTime(bookId: Long, seconds: Int) = resultOf {
        net.content(baseUrl()).writingTime(
            WritingTimeRequest(book_id = bookId, seconds = seconds)
        )
    }

    // ── Helfer ────────────────────────────────────────────────────────────────

    private fun <T> parseError(body: ResponseBody?, serializer: kotlinx.serialization.KSerializer<T>): T? =
        body?.string()?.takeIf { it.isNotBlank() }?.let {
            runCatching { net.jsonParser.decodeFromString(serializer, it) }.getOrNull()
        }

    private fun nowMillis(): Long = System.currentTimeMillis()
}

/** 401 beim Flush: Token verworfen, der Write bleibt pending bis zum Neu-Koppeln. */
class AuthLostException : Exception("HTTP 401")

private fun BookDto.toEntity() = BookEntity(
    id = id, name = name, role = role, ownerEmail = owner_email, buchtyp = buchtyp,
)

// ── Tagebuch-Helfer (geteilt mit der Tree-/Kalender-UI) ──────────────────────

/** `buchtyp`-Wert für Tagebuch-Bücher (Server-Schema). */
const val BUCHTYP_TAGEBUCH = "tagebuch"

/** `error_code`s, nach denen es den Abschnitt am Server nicht mehr gibt. */
private val GONE_CODES = setOf("PAGE_NOT_FOUND", "NOT_FOUND", "HTTP 404", "HTTP 410")

private val WHITESPACE_RE = Regex("""\s+""")
private val DIARY_DATE_RE = Regex("""\d{4}-\d{2}-\d{2}""")
private val DIARY_DATE_PREFIX_RE = Regex("""^(\d{4}-\d{2}-\d{2})\b""")

/** Extrahiert den ISO-Tag `YYYY-MM-DD` aus einem Seitennamen, sonst null. */
fun diaryDateOf(name: String?): String? =
    name?.let { DIARY_DATE_PREFIX_RE.find(it)?.groupValues?.get(1) }

/** Alle Kapitelknoten flach (verschachtelte `subchapters` mit eingeschlossen). */
private fun collectChapters(tree: TreeDto): List<ChapterNodeDto> {
    val out = mutableListOf<ChapterNodeDto>()
    fun rec(c: ChapterNodeDto) { out += c; c.subchapters.forEach(::rec) }
    tree.chapters.forEach(::rec)
    return out
}

/** Alle Seiten des Baums (Top-Level + in Kapiteln). */
internal fun collectPages(tree: TreeDto): List<TreePageDto> =
    tree.topPages + collectChapters(tree).flatMap { it.pages }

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

/**
 * Netz-Budget von [ContentRepository.loadPage], wenn ein Cache vorliegt: so lange
 * wartet das Öffnen eines Abschnitts höchstens auf den Server, dann nimmt es den Cache.
 */
internal const val LOAD_PAGE_NETWORK_BUDGET_MS = 2_500L

package ch.schreibwerkstatt.mobile.data.repo

import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.db.BookEntity
import ch.schreibwerkstatt.mobile.data.db.PageContentHit
import ch.schreibwerkstatt.mobile.data.db.PageEntity
import ch.schreibwerkstatt.mobile.data.db.PageSummary
import ch.schreibwerkstatt.mobile.data.db.PendingWriteEntity
import ch.schreibwerkstatt.mobile.data.db.RejectedWrite
import ch.schreibwerkstatt.mobile.data.db.TreeCacheEntity
import ch.schreibwerkstatt.mobile.data.net.ApiJson
import ch.schreibwerkstatt.mobile.data.net.DevicePingRequest
import ch.schreibwerkstatt.mobile.data.net.NetworkClient
import ch.schreibwerkstatt.mobile.data.net.WritingTimeRequest
import ch.schreibwerkstatt.mobile.data.resultOf
import ch.schreibwerkstatt.mobile.data.net.dto.BookDto
import ch.schreibwerkstatt.mobile.data.net.dto.PageDto
import ch.schreibwerkstatt.mobile.data.net.dto.RevisionDto
import ch.schreibwerkstatt.mobile.data.net.dto.TreeDto
import androidx.room.withTransaction
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.text.Normalizer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/**
 * Zentrale Schreib-/Lese-Schicht. Native Navigation UND der WebView-Editor
 * laufen hierüber (NICHT direkt gegen den Server) — so teilen sie denselben
 * Room-Cache. Online-Flush + Delta-Pull stecken im [SyncEngine].
 */
class ContentRepository(
    private val db: AppDatabase,
    private val net: NetworkClient,
    private val settings: SettingsStore,
    /** Ordner der Notablage für Texte, die sich nicht in die Queue schreiben liessen ([SaveRescue]). */
    rescueDir: File,
) {
    private suspend fun baseUrl(): String = settings.requireServerBaseUrl()

    /**
     * Serialisiert alle Server-gerichteten Sync-Operationen (Push-Flush + Delta-Pull)
     * gegeneinander. Ohne das können Editor-Save, Connectivity-Auto-Flush, manueller
     * Voll-Sync und der stündliche Worker denselben Pending-Write gleichzeitig flushen
     * (Doppel-PUT) bzw. ein Pull eine gerade lokal dirty gewordene Seite überschreiben.
     * Die rein lokale Persistenz eines Saves läuft bewusst NICHT unter diesem Lock,
     * damit ein Save nie hinter einem laufenden Netzwerk-Pull warten muss.
     */
    private val syncMutex = Mutex()

    private val sync by lazy { SyncEngine(db, net, isOpenInEditor = { isOpenInEditor(it) || rescue.holds(it) }) }
    private val writes = PageWriteQueue(db, net, settings, syncMutex)
    private val rescue = SaveRescue(rescueDir)

    /** Ordnet lokale Saves gegen das Zurückführen aus der Notablage; nie über einen Netzaufruf gehalten. */
    private val localSaveMutex = Mutex()
    private val revisions = PageRevisions(db, net, settings, syncMutex, writes)
    private val diary = DiaryEntries(net, settings)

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

    /** Page-ID des Tagebuch-Eintrags für `dateIso` (`YYYY-MM-DD`); legt ihn online an, wenn er fehlt. */
    suspend fun createDiaryEntry(bookId: Long, dateIso: String): Result<Long> = diary.createEntry(bookId, dateIso)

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
     * Roh-Eingabe → FTS4-MATCH-Query: an allem Nicht-Alphanumerischen trennen, wie es der
     * Tokenizer im Index tut («E-Mail» = `e` + `mail`), und je Token Präfix-Match (`token*`)
     * UND-verknüpfen. Liefert null, wenn nichts Durchsuchbares übrig bleibt.
     */
    private fun toFtsMatch(raw: String): String? {
        val tokens = Normalizer.normalize(raw, Normalizer.Form.NFC)
            .split(NON_WORD_RE).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" ") { "$it*" }
    }

    /**
     * Seite für den Editor laden. Liegt für sie ein geretteter Text vor ([rescueSave]), kommt
     * er zuerst zurück in die Queue; geht das nicht, zeigt der Editor ihn trotzdem.
     * Sonst Reihenfolge:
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
        recoverRescued(pageId)
        rescue.get(pageId)?.let { r ->
            val row = resultOf { db.pageDao().byId(pageId) }.getOrNull()
                ?: PageEntity(id = pageId, bookId = bookId, name = r.name)
            return@resultOf row.copy(html = r.html, plain = HtmlText.toPlain(r.html), dirty = true)
        }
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

    // ── Speichern, Konflikte (Delegation an die Schreib-Queue) ────────────────

    /**
     * Editor-Save: lokal persistieren, Pending-Write queuen, dann (best effort)
     * online flushen. Liefert das Resultat des Online-Versuchs.
     */
    suspend fun savePage(pageId: Long, bookId: Long, html: String): SaveResult =
        pushSave(queueSave(pageId, bookId, html))

    /** Rein lokaler Teil eines Saves; danach kann der Text nicht mehr verloren gehen. Liefert die `localId`. */
    suspend fun queueSave(pageId: Long, bookId: Long, html: String): Long = localSaveMutex.withLock {
        // Einen geretteten Text zeigt der Editor beim Öffnen ([loadPage]); dieser Save enthält ihn.
        writes.queueSave(pageId, bookId, html, rescue.get(pageId)).also { rescue.remove(pageId) }
    }

    /**
     * [queueSave] ist beim Verlassen des Abschnitts gescheitert, [html] ist die letzte Kopie:
     * zuerst in die Notablage, dann nochmals in die Queue. Bleibt die Queue verschlossen,
     * führt [recoverRescued] den Text später zurück. Liefert die `localId`, wenn er schon in
     * der Queue ist, sonst null. Lässt er sich nirgends ablegen, meldet ihn [unsecuredSaves].
     */
    suspend fun rescueSave(pageId: Long, bookId: Long, name: String?, html: String): Long? =
        localSaveMutex.withLock {
            val earlier = rescue.get(pageId)
            val page = resultOf { db.pageDao().byId(pageId) }.getOrNull()
            val save = RescuedSave(
                pageId = pageId,
                bookId = bookId,
                name = name ?: page?.name,
                html = html,
                savedAt = System.currentTimeMillis(),
                baseUpdatedAt = if (earlier != null) earlier.baseUpdatedAt else page?.updatedAt,
                baseHtml = if (earlier != null) earlier.baseHtml else page?.baseHtml,
                ownSaveIds = earlier?.ownSaveIds
                    ?: resultOf { db.pendingWriteDao().latestForPage(pageId) }.getOrNull()?.saveIdsForSuccessor().orEmpty(),
            )
            val stored = rescue.write(save)
            resultOf { writes.queueSave(pageId, bookId, html, save) }
                .onSuccess { rescue.remove(pageId) }
                .onFailure { rescue.hold(save, stored) }
                .getOrNull()
        }

    /**
     * Gerettete Texte zurück in die Queue führen (nur den von [pageId] oder alle). Was weiter
     * scheitert, bleibt liegen; ein nur im Speicher gehaltener Text wird dabei erneut abgelegt.
     */
    suspend fun recoverRescued(pageId: Long? = null) {
        for (id in rescue.held.value.keys) {
            if (pageId != null && id != pageId) continue
            localSaveMutex.withLock {
                val held = rescue.held.value[id] ?: return@withLock
                resultOf {
                    // Ein jüngerer Eintrag enthält den Text schon (Prozess-Tod vor dem Aufräumen).
                    val queued = db.pendingWriteDao().latestForPage(id)
                    if (queued == null || queued.createdAt <= held.save.savedAt) {
                        writes.queueSave(id, held.save.bookId, held.save.html, held.save)
                    }
                }.onSuccess { rescue.remove(id) }
                    .onFailure { if (!held.stored && rescue.write(held.save)) rescue.hold(held.save, stored = true) }
            }
        }
    }

    /** Texte, die weder in die Datenbank noch in die Notablage gingen: Der Nutzer muss es wissen. */
    val unsecuredSaves: Flow<List<UnsecuredSave>> = flow { emitAll(rescue.held) }
        .map { all -> all.values.filter { !it.stored }.map { UnsecuredSave(it.save.pageId, it.save.name, it.save.savedAt) } }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    /** Der Nutzer hat sich für den Server-Stand entschieden: auch der gerettete Text ist verworfen. */
    private suspend fun dropRescued(pageId: Long) = localSaveMutex.withLock { rescue.remove(pageId) }

    /** Online-Versuch für [localId], serialisiert gegen andere Flushes/Pulls. */
    suspend fun pushSave(localId: Long): SaveResult = writes.pushSave(localId)

    /** Noch nicht aufgelöster Konflikt des Abschnitts, sonst null. */
    suspend fun openConflict(pageId: Long): PendingWriteEntity? = writes.openConflict(pageId)

    /** Beide Konflikt-Fassungen als Klartext; verändert nichts. */
    suspend fun conflictPreview(pageId: Long): Result<ConflictPreview> = writes.conflictPreview(pageId)

    /** Konflikt auflösen: Server-Stand übernehmen, lokale Änderung verwerfen. */
    suspend fun resolveWithServerVersion(pageId: Long): Result<PageEntity> =
        writes.resolveWithServerVersion(pageId).onSuccess { dropRescued(pageId) }

    /** Konflikt auflösen: Server-Stand bewusst mit der lokalen Fassung überschreiben. */
    suspend fun resolveWithLocalVersion(pageId: Long): Result<PageEntity> = writes.resolveWithLocalVersion(pageId)

    /** Hat der Abschnitt lokale Änderungen, die noch nicht am Server sind (jeder Status)? */
    suspend fun hasUnsyncedChanges(pageId: Long): Boolean =
        rescue.holds(pageId) || writes.hasUnsyncedChanges(pageId)

    /** Ausstehenden Write dieses Abschnitts jetzt senden; true = danach ist nichts mehr ungesynct. */
    suspend fun flushPage(pageId: Long): Boolean {
        recoverRescued(pageId)
        return writes.flushPage(pageId) && !rescue.holds(pageId)
    }

    // ── Abschnitts-Versionen (Delegation) ─────────────────────────────────────

    /** Versionsliste eines Abschnitts (Metadaten, ohne HTML-Body). */
    suspend fun pageRevisions(pageId: Long): Result<List<RevisionDto>> = revisions.list(pageId)

    /** Eine Revision mit `body_html`, dazu die Meta ihrer Vorgängerin (null bei der ältesten). */
    suspend fun pageRevision(pageId: Long, revId: Long): Result<Pair<RevisionDto, RevisionDto?>> =
        revisions.get(pageId, revId)

    /** Auf eine frühere Revision zurücksetzen; siehe [RestoreConflictException] für den fremden Stand. */
    suspend fun restoreRevision(
        pageId: Long,
        revId: Long,
        confirmed: RestoreConflictException? = null,
    ): Result<PageEntity> = revisions.restore(pageId, revId, confirmed).onSuccess { dropRescued(pageId) }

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
        if (cached.dirty || rescue.holds(pageId)) return@withLock null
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
        if (rescue.holds(page.id) || db.pageDao().byId(page.id)?.dirty == true) return@withTransaction false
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
     * Gerettete Texte in die Queue zurückführen, dann wartende und gesperrte Writes senden, mit [retryRejected] auch abgelehnte. Ein 401
     * bricht den Lauf ab (Result.failure); die Writes bleiben pending.
     */
    suspend fun flushPending(retryRejected: Boolean = false): Result<Int> = syncMutex.withLock {
        recoverRescued()
        val statuses = PendingWriteEntity.AUTO_RETRY +
            if (retryRejected) listOf(PendingWriteEntity.STATUS_FAILED) else emptyList()
        sync.flushPending(statuses) { localId -> writes.flushOne(localId) }
    }

    /** Anzahl Abschnitte, deren Änderung noch von selbst gesendet wird (wartend oder gesperrt). */
    fun observePendingCount(): Flow<Int> =
        db.pendingWriteDao().observeCount(PendingWriteEntity.AUTO_RETRY).distinctUntilChanged()

    /** Vom Server dauerhaft abgelehnte Änderungen — warten auf den Nutzer. */
    fun observeRejected(): Flow<List<RejectedWrite>> =
        db.pendingWriteDao().observeRejected().distinctUntilChanged()

    /** Eine abgelehnte Änderung erneut senden. */
    suspend fun retryRejected(localId: Long): SaveResult = pushSave(localId)

    /** Eine abgelehnte Änderung aufgeben: Der Abschnitt zeigt wieder den Stand, auf dem sie aufbaute. */
    suspend fun discardRejected(localId: Long) = writes.discardRejected(localId)

    /**
     * Alles, was dieses Gerät noch nicht zum Server gebracht hat (jeder Status): Abschnitte,
     * neue Ideen, Ideen-Änderungen und Recherche-Fundstücke, dazu gerettete Texte —
     * [clearLocalData] löscht sie.
     */
    fun observeUnsynced(): Flow<Int> = combine(
        db.pendingWriteDao().observeUnsynced(),
        flow { emitAll(rescue.held) }.flowOn(Dispatchers.IO),
    ) { queued, rescued -> queued + rescued.size }.distinctUntilChanged()

    suspend fun unsyncedCount(): Int = observeUnsynced().first()

    /**
     * Lokalen Cache samt Queues und Sync-Cursorn leeren — beim Koppeln mit einem
     * ANDEREN Server: IDs sind serverlokal, die alten Queues würden sonst fremde IDs
     * gegen den neuen Server senden. Die Bildkopien der Recherche-Queue gehen mit.
     */
    suspend fun clearLocalData() = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            val images = db.researchOutboxDao().imagePaths()
            db.clearAllTables()
            images.forEach { File(it).delete() }
        }
        localSaveMutex.withLock { rescue.clear() }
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
}

private val NON_WORD_RE = Regex("""[^\p{L}\p{N}]+""")

private fun BookDto.toEntity() = BookEntity(
    id = id, name = name, role = role, ownerEmail = owner_email, buchtyp = buchtyp,
)

/**
 * Netz-Budget von [ContentRepository.loadPage], wenn ein Cache vorliegt: so lange
 * wartet das Öffnen eines Abschnitts höchstens auf den Server, dann nimmt es den Cache.
 */
internal const val LOAD_PAGE_NETWORK_BUDGET_MS = 2_500L

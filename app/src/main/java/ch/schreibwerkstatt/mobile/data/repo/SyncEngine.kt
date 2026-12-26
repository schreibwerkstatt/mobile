package ch.schreibwerkstatt.mobile.data.repo

import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.db.PageEntity
import ch.schreibwerkstatt.mobile.data.db.PendingWriteEntity
import ch.schreibwerkstatt.mobile.data.db.SyncCursorEntity
import ch.schreibwerkstatt.mobile.data.net.ContentApi
import ch.schreibwerkstatt.mobile.data.net.NetworkClient
import ch.schreibwerkstatt.mobile.data.resultOf
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Delta-Pull (`GET /content/books/:id/sync`) + Flush der Pending-Write-Queue.
 *
 * Pull-Schleife: solange `has_more`, mit `cursor {since, since_id}`
 * weiterpaginieren; Cursor in Room persistieren. Erstaufruf ohne Cursor =
 * Baseline (gesamtes Buch).
 *
 * [isOpenInEditor]: Abschnitte, die gerade ein Editor zeigt, lässt der Pull aus.
 * Ihre Basis (`updatedAt`/`baseHtml`) muss dem Stand entsprechen, den der Editor
 * zeigt — rückte der Pull sie vor, ginge der nächste Save mit passendem Stempel
 * raus und überschriebe den fremden Stand still, statt auf dem Server zu mergen.
 * Den Server-Stand holt sich der Editor selbst (siehe ContentRepository
 * .serverUpdateForEditor).
 */
class SyncEngine(
    private val db: AppDatabase,
    private val net: NetworkClient,
    private val isOpenInEditor: (pageId: Long) -> Boolean = { false },
) {
    suspend fun pullBook(bookId: Long, baseUrl: suspend () -> String): Result<Unit> = resultOf {
        val api = net.content(baseUrl())
        var cursor = db.syncCursorDao().forBook(bookId)
        var since = cursor?.since
        var sinceId = cursor?.sinceId
        var nowIso: String? = null

        var guard = 0
        var deletionsCapped = false
        while (true) {
            val resp = api.sync(bookId, since, sinceId, limit = 200)
            nowIso = resp.now
            if (resp.pages.isNotEmpty()) {
                // HTML→Klartext-Strippen ist CPU-Arbeit → vom (oft Main-)Aufrufer-
                // Dispatcher wegziehen, damit der Pull die UI nicht ruckeln lässt.
                // (Ausserhalb der DB-Transaktion, damit diese kurz bleibt.)
                val candidates = withContext(Dispatchers.Default) {
                    resp.pages.map { p ->
                        PageEntity(
                            id = p.page_id,
                            bookId = bookId,
                            chapterId = p.chapter_id,
                            name = p.page_name,
                            html = p.html,
                            plain = HtmlText.toPlain(p.html),
                            updatedAt = p.updated_at,
                            dirty = false,
                            baseHtml = p.html,
                        )
                    }
                }
                // Dirty-Recheck UND Upsert atomar in einer Transaktion: schliesst das
                // TOCTOU-Fenster, in dem ein zwischen Prüfung und Upsert eintreffender
                // lokaler Save die Seite dirty macht und sonst überschrieben würde.
                // Lokal-dirty Seiten behalten so garantiert ihren Pending-Write-Vorrang.
                db.withTransaction {
                    val (held, fresh) = candidates.partition { isHeld(it.id) }
                    if (fresh.isNotEmpty()) db.pageDao().upsertAll(fresh)
                    // Der Cursor rückt über sie hinweg: vormerken, sonst blieben sie alt, bis
                    // sie am Server zufällig wieder geändert werden.
                    val missed = held.filter { db.pageDao().byId(it.id)?.updatedAt != it.updatedAt }
                    if (missed.isNotEmpty()) db.pageDao().markNeedsRefresh(missed.map { it.id })
                }
            }
            // Serverseitige Löschungen nachziehen (idempotent).
            if (resp.deleted.isNotEmpty()) removeDeleted(resp.deleted.map { it.page_id })
            if (resp.deleted_has_more) deletionsCapped = true
            // Cursor fortschreiben.
            val prevSince = since
            val prevSinceId = sinceId
            resp.cursor?.let { c ->
                since = c.since ?: since
                sinceId = c.since_id ?: sinceId
            }
            if (!resp.has_more) break
            // Schutz gegen Endlosschleife: has_more=true, aber der Cursor bewegt sich nicht
            // (Server liefert keinen/denselben Cursor) → sonst identische Anfrage in Endlosschleife.
            if (since == prevSince && sinceId == prevSinceId) break
            if (++guard >= MAX_PULL_PAGES) break
        }

        // `deleted` gedeckelt → vollständiger Abgleich über den Baum: nicht-dirty
        // Seiten, die dort fehlen, sind serverseitig weg.
        if (deletionsCapped) {
            val keep = collectPages(api.tree(bookId)).mapTo(HashSet()) { it.id }
            if (keep.isNotEmpty()) removeDeleted(db.pageDao().idsForBook(bookId).filter { it !in keep })
        }

        db.syncCursorDao().put(
            SyncCursorEntity(
                bookId = bookId,
                since = since,
                sinceId = sinceId,
                lastSyncedAt = nowIso,
            )
        )
        refreshSkipped(api, bookId)
    }

    /** Zeigt ihn ein Editor oder wartet eine lokale Änderung, fasst der Pull den Abschnitt nicht an. */
    private suspend fun isHeld(pageId: Long): Boolean =
        isOpenInEditor(pageId) || db.pageDao().byId(pageId)?.dirty == true

    /**
     * Am Server gelöschte Abschnitte aus dem Cache nehmen. Ein dirty Abschnitt bleibt (sein
     * Pending-Write hat Vorrang, der Flush scheitert dann sichtbar), ebenso ein offener: Ohne
     * Cache-Zeile verlöre der nächste Save seine Basis. Beide prüft [refreshSkipped] später.
     */
    private suspend fun removeDeleted(ids: List<Long>) {
        // In Portionen: SQLite erlaubt vor Android 12 höchstens 999 Variablen pro Abfrage.
        for (chunk in ids.chunked(SQL_CHUNK)) db.withTransaction {
            val (held, gone) = chunk.partition { isHeld(it) }
            db.pageDao().deleteCleanByIds(gone)
            db.pageDao().markNeedsRefresh(held)
        }
    }

    /**
     * Früher ausgelassene Abschnitte einzeln nachholen, sobald sie weder offen noch dirty
     * sind. Best effort: Was scheitert, bleibt für den nächsten Pull vorgemerkt.
     */
    private suspend fun refreshSkipped(api: ContentApi, bookId: Long) {
        for (id in db.pageDao().needingRefresh(bookId)) {
            if (isOpenInEditor(id)) continue
            val dto = try {
                api.page(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is HttpException && e.code() == 404) removeDeleted(listOf(id))
                if (e is IOException) return
                continue
            }
            val plain = withContext(Dispatchers.Default) { HtmlText.toPlain(dto.html) }
            db.withTransaction {
                val cached = db.pageDao().byId(id)
                if (cached == null || isHeld(id)) return@withTransaction
                db.pageDao().upsert(
                    cached.copy(
                        chapterId = dto.chapter_id ?: cached.chapterId,
                        name = dto.name ?: cached.name,
                        html = dto.html,
                        plain = plain,
                        updatedAt = dto.updated_at,
                        baseHtml = dto.html,
                        needsRefresh = false,
                    )
                )
            }
        }
    }

    /**
     * Flush aller Writes mit einem der [statuses], älteste zuerst. Delegiert den eigentlichen
     * PUT an [putOne] (ContentRepository.flushOne), das den Write frisch aus der
     * Queue liest und 409/423 in Status übersetzt. Liefert Anzahl erfolgreich
     * bestätigter Writes. Wirft [putOne] (401), bricht der ganze Lauf ab.
     */
    suspend fun flushPending(
        statuses: List<String> = PendingWriteEntity.AUTO_RETRY,
        putOne: suspend (localId: Long) -> SaveResult,
    ): Result<Int> = resultOf {
        val pending = db.pendingWriteDao().byStatuses(statuses)
        var ok = 0
        for (w in pending) {
            when (putOne(w.localId)) {
                is SaveResult.Saved -> ok++
                // Übrige: Status wurde in flushOne gesetzt; nicht abbrechen,
                // damit andere Seiten trotzdem durchlaufen.
                else -> Unit
            }
        }
        ok
    }

    private companion object {
        /** Harte Obergrenze an Pull-Seiten pro Buch — Backstop gegen einen fehlerhaften Server. */
        const val MAX_PULL_PAGES = 10_000

        const val SQL_CHUNK = 500
    }
}

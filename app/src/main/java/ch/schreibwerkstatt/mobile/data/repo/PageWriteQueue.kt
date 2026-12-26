package ch.schreibwerkstatt.mobile.data.repo

import androidx.room.withTransaction
import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.db.PageEntity
import ch.schreibwerkstatt.mobile.data.db.PendingWriteEntity
import ch.schreibwerkstatt.mobile.data.net.ApiException
import ch.schreibwerkstatt.mobile.data.net.ContentApi
import ch.schreibwerkstatt.mobile.data.net.Delivery
import ch.schreibwerkstatt.mobile.data.net.NetworkClient
import ch.schreibwerkstatt.mobile.data.net.dto.PageConflictDto
import ch.schreibwerkstatt.mobile.data.net.dto.PageDto
import ch.schreibwerkstatt.mobile.data.net.dto.PageLockedDto
import ch.schreibwerkstatt.mobile.data.net.dto.SavePageRequest
import ch.schreibwerkstatt.mobile.data.net.errorCodeOrStatus
import ch.schreibwerkstatt.mobile.data.net.parseErrorBody
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import ch.schreibwerkstatt.mobile.data.resultOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.Response
import kotlin.coroutines.cancellation.CancellationException

/**
 * Schreib-Queue der Abschnitte: lokal sichern, an den Server senden, Konflikte auflösen.
 * Teil von [ContentRepository] (dem einzigen Eintrittspunkt) — nicht direkt benutzen.
 *
 * [syncMutex] gehört dem Repository: Er serialisiert Push und Pull gegeneinander.
 */
internal class PageWriteQueue(
    private val db: AppDatabase,
    private val net: NetworkClient,
    private val settings: SettingsStore,
    private val syncMutex: Mutex,
) {
    /**
     * Erster Teil eines Saves, rein lokal: Text in den Cache (dirty), Pending-Write in die
     * Queue. Danach kann der Text nicht mehr verloren gehen — die EditorBridge quittiert
     * dem Editor den Save darum hier und nicht erst nach [pushSave], das hinter einem
     * laufenden Pull oder in einem Netz-Timeout hängen kann. Liefert die `localId`.
     *
     * Atomar, damit nach einem Prozess-Tod/Cancel nie eine dirty-Seite OHNE zugehörigen
     * Pending-Write zurückbleibt (die sonst weder gepusht noch gepullt würde → eingefroren).
     *
     * [rescued]: Der Text stammt aus der Notablage oder baut auf ihr auf ([SaveRescue]). Dann
     * gilt ihre Basis, nicht der womöglich neuere Cache-Stand, damit der Server mergt oder
     * einen Konflikt meldet, statt still überschrieben zu werden.
     */
    suspend fun queueSave(pageId: Long, bookId: Long, html: String, rescued: RescuedSave? = null): Long {
        val deviceId = settings.deviceId()
        return db.withTransaction {
            // Basis-Stand in derselben Transaktion VOR der lokalen Mutation lesen:
            // updateHtml lässt updatedAt unberührt, hier steht also der zuletzt
            // bestätigte Server-Stand. Geht als expected_updated_at mit, damit der Server
            // einen Fremd-Save als 409 erkennt. Bestätigt ein gerade laufender Flush
            // danach einen älteren Write, hebt er diese Basis nach (siehe flushOne).
            // Das Basis-HTML gehört zu diesem Stempel und geht als base_html mit.
            val base = db.pageDao().byId(pageId)
            val fromRescue = rescued?.baseUpdatedAt != null
            val baseUpdatedAt = if (fromRescue) rescued.baseUpdatedAt
                else base?.updatedAt ?: UNKNOWN_BASE.takeIf { rescued != null }
            val baseHtml = if (fromRescue) rescued.baseHtml else base?.baseHtml
            if (base != null) {
                if (base.updatedAt != baseUpdatedAt) db.pageDao().updateServerStamp(pageId, baseUpdatedAt, baseHtml)
                db.pageDao().updateHtml(pageId, html, HtmlText.toPlain(html), dirty = true)
            } else {
                // Der Abschnitt ist aus dem Cache verschwunden, während der Editor ihn zeigte.
                // Ohne Zeile läge der Text nur in der Queue und liesse sich nicht mehr öffnen.
                db.pageDao().upsert(
                    PageEntity(
                        id = pageId, bookId = bookId, name = rescued?.name, html = html,
                        plain = HtmlText.toPlain(html), updatedAt = baseUpdatedAt, dirty = true, baseHtml = baseHtml,
                    )
                )
            }
            // Ersetzt dieser Save einen noch ausstehenden Write, erbt er dessen Kennungen:
            // War der schon unterwegs und die Antwort ging verloren, steht sein Stand
            // vielleicht schon am Server — der Flush darf dann nicht gegen sich selbst 409en.
            // Gilt für jeden Status: auch ein gesperrter/abgelehnter Write kann erneut
            // rausgegangen sein. Der neue Stand ersetzt sie alle — eine liegen gebliebene
            // Zeile meldete sonst einen Zustand, den es nicht mehr gibt.
            val ownSaveIds = (rescued?.ownSaveIds.orEmpty() +
                db.pendingWriteDao().latestForPage(pageId)?.saveIdsForSuccessor().orEmpty())
                .distinct().takeLast(PendingWriteEntity.MAX_OWN_SAVE_IDS)
            db.pendingWriteDao().deleteAllForPage(pageId)
            db.pendingWriteDao().insert(
                PendingWriteEntity(
                    pageId = pageId,
                    bookId = bookId,
                    html = html,
                    deviceId = deviceId,
                    createdAt = System.currentTimeMillis(),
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
     * der Aufrufer hält bereits [syncMutex] (pushSave / flushPending / resolve*).
     *
     * Der Write wird erst HIER (unter dem Lock) frisch aus der Queue gelesen: Ein
     * Snapshot von vor dem Lock könnte inzwischen von einem neueren Save ersetzt oder
     * von einem vorherigen Flush umbasiert worden sein. Ist er weg, wurde er überholt —
     * der neuere Write meldet sein eigenes Resultat.
     *
     * Save-Kennung: `sentAt` wird in derselben Transaktion wie das Lesen gesetzt, BEVOR
     * der Request rausgeht — ein gleichzeitiger [queueSave] sieht den Write damit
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
    suspend fun flushOne(
        localId: Long,
        forceBase: String? = null,
        forceBaseHtml: String? = null,
        verifyConflict: Boolean = true,
    ): SaveResult {
        val w = db.withTransaction {
            db.pendingWriteDao().byId(localId)?.also {
                if (it.sentAt == null) db.pendingWriteDao().markSent(localId, System.currentTimeMillis())
            }
        } ?: return SaveResult.Superseded
        val pageId = w.pageId
        val api = try {
            net.content(settings.requireServerBaseUrl())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SaveResult.Queued
        }
        val expected = forceBase ?: w.baseUpdatedAt
        val baseHtml = if (forceBase != null) forceBaseHtml else w.baseHtml
        val resp: Response<PageDto> = try {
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
                // Antwort verloren ging (Server vor api 17 melden dort kein `merged`).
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
                val c = parseErrorBody(resp.errorBody(), PageConflictDto.serializer())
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
                val l = parseErrorBody(resp.errorBody(), PageLockedDto.serializer())
                db.pendingWriteDao().setRejected(
                    localId, PendingWriteEntity.STATUS_LOCKED, l?.locked_by_email
                )
                SaveResult.Locked(l?.locked_by_email, l?.expires_at)
            }
            Delivery.of(resp.code()).transient -> {
                // Vorübergehend (408/429/5xx): pending LASSEN, damit der
                // nächste flushPending es erneut versucht. Als FAILED zu parken hiesse,
                // die dirty-Seite friert ein (Pull überspringt dirty, flushPending retryt
                // nur pending) — bis der Nutzer sie zufällig neu editiert.
                db.pendingWriteDao().setStatus(localId, PendingWriteEntity.STATUS_PENDING, resp.errorCodeOrStatus())
                SaveResult.Queued
            }
            else -> {
                // Dauerhafte Ablehnung (übrige 4xx): von selbst nicht wiederholen, als
                // failed parken — sichtbar in Editor, Sync-Streifen und Einstellungen.
                val code = resp.errorCodeOrStatus()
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
        api: ContentApi,
        w: PendingWriteEntity,
    ): PageDto? {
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
    suspend fun resolveWithServerVersion(pageId: Long): Result<PageEntity> = resultOf {
        syncMutex.withLock {
            val dto = net.content(settings.requireServerBaseUrl()).page(pageId)
            // Alle Pending-Writes der Seite verwerfen (auch verwaiste conflict/failed-Zeilen),
            // sonst maskiert eine liegen gebliebene Zeile den aufgelösten Konflikt.
            // Atomar mit dem Cache-Update: ein dazwischen fallender Save liesse sonst eine
            // dirty-Seite ohne Pending-Write zurück (eingefroren).
            applyServerVersionDiscardingQueue(pageId, dto.html, dto.updated_at, dto.name)
        }
    }

    suspend fun applyServerVersionDiscardingQueue(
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
        val serverHtml = net.content(settings.requireServerBaseUrl()).page(pageId).html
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
    suspend fun resolveWithLocalVersion(pageId: Long): Result<PageEntity> = resultOf {
        syncMutex.withLock {
            val pending = db.pendingWriteDao().latestForPage(pageId)
                ?: error("Kein lokaler Stand für Seite $pageId")
            val server = net.content(settings.requireServerBaseUrl()).page(pageId)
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
                // Zurück auf der Basis, nicht auf dem Server-Stand: ein beim Pull
                // übergangener neuerer Stand fehlt weiterhin.
                if (page.needsRefresh) db.pageDao().markNeedsRefresh(listOf(w.pageId))
            }
        }
    }
}

/** 401 beim Flush: Token verworfen, der Write bleibt pending bis zum Neu-Koppeln. */
class AuthLostException : Exception("HTTP 401")

/**
 * Stempel für einen geretteten Text ohne bekannte Basis: Er passt auf keinen Server-Stand,
 * der Push endet also im Konfliktdialog. Ganz ohne Stempel überschriebe der Server still.
 */
internal const val UNKNOWN_BASE = "1970-01-01T00:00:00.000Z"

/** `error_code`s, nach denen es den Abschnitt am Server nicht mehr gibt. */
private val GONE_CODES = setOf("PAGE_NOT_FOUND", "NOT_FOUND", "HTTP 404", "HTTP 410")

package ch.schreibwerkstatt.mobile.data.repo

import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.db.PageEntity
import ch.schreibwerkstatt.mobile.data.net.NetworkClient
import ch.schreibwerkstatt.mobile.data.net.dto.PageConflictDto
import ch.schreibwerkstatt.mobile.data.net.dto.RestoreRequest
import ch.schreibwerkstatt.mobile.data.net.dto.RevisionDto
import ch.schreibwerkstatt.mobile.data.net.parseErrorBody
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import ch.schreibwerkstatt.mobile.data.resultOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Abschnitts-Versionen: lesen und wiederherstellen. Teil von [ContentRepository]. */
internal class PageRevisions(
    private val db: AppDatabase,
    private val net: NetworkClient,
    private val settings: SettingsStore,
    private val syncMutex: Mutex,
    private val writes: PageWriteQueue,
) {
    /** Versionsliste einer Seite (Metadaten, ohne HTML-Body). */
    suspend fun list(pageId: Long): Result<List<RevisionDto>> = resultOf {
        net.content(settings.requireServerBaseUrl()).revisions(pageId).revisions
    }

    /**
     * Eine einzelne Revision inkl. vollem `body_html` (für die Vorschau), dazu die Meta
     * ihrer unmittelbaren Vorgängerin (`prev`, ohne Body; null bei der ältesten).
     */
    suspend fun get(pageId: Long, revId: Long): Result<Pair<RevisionDto, RevisionDto?>> = resultOf {
        val resp = net.content(settings.requireServerBaseUrl()).revision(pageId, revId)
        val rev = resp.revision ?: error("Revision $revId nicht gefunden")
        rev to resp.prev
    }

    /**
     * Seite auf eine frühere Revision zurücksetzen. Der Server legt dabei eine neue
     * `main`-Revision an; danach holen wir den frischen Seitenstand und übernehmen ihn
     * in den lokalen Cache (und verwerfen evtl. Pending-Writes — „Server gewinnt").
     *
     * Mitgeschickt wird der Stempel des Cache-Stands: Hat inzwischen jemand anders
     * gespeichert, schreibt der Server nichts und es kommt [RestoreConflictException].
     * Nach der Rückfrage geht sie als [confirmed] wieder herein — dann gilt der Stempel
     * des bestätigten fremden Stands, und ein noch neuerer führt erneut zur Rückfrage.
     */
    suspend fun restore(
        pageId: Long,
        revId: Long,
        confirmed: RestoreConflictException? = null,
    ): Result<PageEntity> = resultOf {
        syncMutex.withLock {
            val api = net.content(settings.requireServerBaseUrl())
            val cached = db.pageDao().byId(pageId)
            val expected = if (confirmed != null) confirmed.serverUpdatedAt else cached?.updatedAt
            var resp = api.restoreRevision(pageId, revId, RestoreRequest(expected_updated_at = expected))
            if (resp.code() == 409 && confirmed == null && cached != null && !cached.dirty) {
                // Nach einem Server-Merge ist der Cache-Stempel absichtlich veraltet (siehe
                // PageWriteQueue.flushOne), der Inhalt aber aktuell. Zeigt der Cache genau den
                // Server-Stand, geht nichts Fremdes verloren und es gibt nichts zu fragen.
                val server = api.page(pageId)
                if (HtmlText.sameContent(server.html, cached.html)) {
                    resp = api.restoreRevision(pageId, revId, RestoreRequest(expected_updated_at = server.updated_at))
                }
            }
            if (resp.code() == 409) {
                val c = parseErrorBody(resp.errorBody(), PageConflictDto.serializer())
                // Ohne Stempel würde die Bestätigung jeden Stand überschreiben, auch einen noch
                // neueren. Darum nachladen; geht das nicht, scheitert das Wiederherstellen.
                val stamp = c?.server_updated_at ?: api.page(pageId).updated_at ?: throw retrofit2.HttpException(resp)
                throw RestoreConflictException(
                    serverUpdatedAt = stamp,
                    serverEditor = c?.server_editor_device ?: c?.server_editor_name,
                )
            }
            if (!resp.isSuccessful) throw retrofit2.HttpException(resp)
            val dto = api.page(pageId)
            writes.applyServerVersionDiscardingQueue(pageId, dto.html, dto.updated_at, dto.name)
        }
    }
}

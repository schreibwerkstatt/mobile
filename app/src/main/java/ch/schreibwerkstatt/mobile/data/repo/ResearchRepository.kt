package ch.schreibwerkstatt.mobile.data.repo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.db.ResearchOutboxEntity
import ch.schreibwerkstatt.mobile.data.net.ApiException
import ch.schreibwerkstatt.mobile.data.net.ApiJson
import ch.schreibwerkstatt.mobile.data.net.NetworkClient
import ch.schreibwerkstatt.mobile.data.net.ResearchApi
import ch.schreibwerkstatt.mobile.data.net.withApiErrors
import ch.schreibwerkstatt.mobile.data.resultOf
import ch.schreibwerkstatt.mobile.data.net.dto.CreateResearchRequest
import ch.schreibwerkstatt.mobile.data.net.dto.ResearchItemDto
import ch.schreibwerkstatt.mobile.data.net.dto.ResearchUrlDto
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import java.util.UUID

/** Eingaben des Erfassen-Formulars. [url] ist bereits normalisiert und geprüft (oder leer). */
data class ResearchDraft(
    val bookId: Long,
    val url: String,
    val title: String,
    val note: String,
    val imageUri: Uri? = null,
    val imageMime: String? = null,
)

/** Ausgang eines Erfassens nach dem ersten Sendeversuch. */
sealed interface CaptureOutcome {
    /** Angelegt (Bild/Text nachladen kann noch im Hintergrund laufen). */
    data object Saved : CaptureOutcome
    /** Offline vorgemerkt — wird bei Verbindung gesendet. */
    data object Queued : CaptureOutcome
    /** `409 DUPLICATE_URL`: Rückfrage «trotzdem speichern?» über [localId]. */
    data class Duplicate(val localId: Long, val existingTitle: String?) : CaptureOutcome
    /** Abgewiesen ([code] = `error_code` des Servers oder [ResearchRepository.CODE_IMAGE_UNREADABLE]); die Zeile ist verworfen, das Formular bleibt. */
    data class Rejected(val code: String) : CaptureOutcome
}

/**
 * Zugriff auf das buchweite Recherche-/Wissensboard (`routes/research.js`).
 *
 * Bewusst **eigenständig** neben [ContentRepository]: Recherche-Items sind keine
 * Buchinhalte (Abschnitte/Kapitel) und laufen serverseitig nicht über die Content-
 * Store-Facade — die „ContentRepository = einziger Content-Eintrittspunkt"-Regel
 * betrifft sie nicht. Lesen ist online (kein Cache); **Erfassen läuft über die
 * [ResearchOutbox]**: offline vorgemerkt, Bild und „Text nachladen" als Folgeschritte.
 */
class ResearchRepository(
    private val net: NetworkClient,
    private val settings: SettingsStore,
    private val db: AppDatabase,
    private val outbox: ResearchOutbox,
    private val appContext: Context,
) {
    private suspend fun baseUrl(): String =
        settings.serverBaseUrlOnce() ?: error("Keine Server-URL konfiguriert")

    /**
     * Alle Recherche-Items eines Buchs (angeheftete zuerst, dann nach `updated_at`),
     * seitenweise nachgeladen bis eine Seite kürzer als das Limit ist. Verweigert der
     * Server die volle Form (Token ohne `content:write`), gilt die Client-Form. Ein Server
     * vor api 8 ignoriert `offset`: bringt eine Seite nichts Neues, ist die Liste
     * [ResearchList.truncated].
     */
    suspend fun list(bookId: Long): Result<ResearchList> = resultOf {
        val api = net.research(baseUrl())
        var view: String? = ResearchApi.VIEW_BOARD
        // Nach id: verschiebt sich die Sortierung zwischen zwei Seiten, kommt ein Item doppelt.
        val items = LinkedHashMap<Long, ResearchItemDto>()
        var offset = 0
        while (true) {
            val page = try {
                withApiErrors { api.list(bookId, view = view, offset = offset.takeIf { it > 0 }) }
            } catch (e: ApiException) {
                if (view == null || e.status != 403 || e.code != "DEVICE_SCOPE_FORBIDDEN") throw e
                view = null
                continue
            }
            val before = items.size
            page.forEach { items.putIfAbsent(it.id, it) }
            val last = page.size < ResearchApi.LIST_LIMIT
            if (last || items.size == before) {
                return@resultOf ResearchList(items.values.toList(), truncated = !last)
            }
            offset += page.size
        }
        @Suppress("UNREACHABLE_CODE") // while (true) hat für den Compiler den Typ Unit
        error("unreachable")
    }

    /** Vorgemerkte Erfassungen dieses Buchs (wartend, Dublette, abgewiesen). */
    fun observeQueued(bookId: Long): Flow<List<QueuedResearch>> =
        db.researchOutboxDao().observeForBook(bookId).map { rows ->
            rows.mapNotNull { row ->
                val op = runCatching { ApiJson.decodeFromString(ResearchCaptureOp.serializer(), row.payload) }
                    .getOrNull() ?: return@mapNotNull null
                QueuedResearch(
                    localId = row.localId,
                    title = op.request.title,
                    url = op.request.urls.firstOrNull()?.url,
                    note = op.request.body,
                    hasImage = row.imagePath != null,
                    status = row.status,
                    serverNote = row.note,
                    created = row.step > ResearchOutboxEntity.STEP_CREATE,
                )
            }
        }

    /**
     * Erfassen: lokal vormerken (Bild als Kopie im App-Speicher — die Leseberechtigung
     * eines geteilten `content://` hält nicht bis zum Nachsenden), dann sofort senden.
     */
    suspend fun capture(draft: ResearchDraft): CaptureOutcome {
        val url = draft.url.trim().takeIf { it.isNotEmpty() }
        val note = draft.note.trim().takeIf { it.isNotEmpty() }
        val request = CreateResearchRequest(
            book_id = draft.bookId,
            // Ohne Link ist es eine Notiz; ein Bild macht der Server beim Upload zur Bild-Art.
            kind = if (url != null) "link" else "note",
            title = draft.title.trim().takeIf { it.isNotEmpty() },
            body = note,
            urls = url?.let { listOf(ResearchUrlDto(url = it)) } ?: emptyList(),
        )
        // Bild nicht lesbar (Freigabe erloschen, Speicher voll): nichts anlegen und sagen,
        // statt das Fundstück still ohne sein Bild zu speichern.
        val image = draft.imageUri?.let {
            copyImage(it, draft.imageMime) ?: return CaptureOutcome.Rejected(CODE_IMAGE_UNREADABLE)
        }
        val localId = outbox.enqueue(
            ResearchOutboxEntity(
                bookId = draft.bookId,
                payload = ApiJson.encodeToString(
                    ResearchCaptureOp.serializer(),
                    ResearchCaptureOp(request, scrape = url != null && note == null),
                ),
                imagePath = image?.first,
                imageMime = image?.second,
                createdAt = 0,
            )
        )
        outbox.flush()
        return outcomeOf(localId)
    }

    /** Rückfrage zur Dublette: [keep] = trotzdem speichern (`allow_duplicate`), sonst verwerfen. */
    suspend fun resolveDuplicate(localId: Long, keep: Boolean): CaptureOutcome? {
        if (!keep) {
            outbox.discard(localId)
            return null
        }
        val row = db.researchOutboxDao().byId(localId) ?: return CaptureOutcome.Saved
        val op = ApiJson.decodeFromString(ResearchCaptureOp.serializer(), row.payload)
        val forced = op.copy(request = op.request.copy(allow_duplicate = true))
        db.researchOutboxDao().retryWith(localId, ApiJson.encodeToString(ResearchCaptureOp.serializer(), forced))
        outbox.flush()
        return outcomeOf(localId)
    }

    /** Vorgemerkte Erfassung verwerfen (samt Bildkopie). */
    suspend fun discard(localId: Long) = outbox.discard(localId)

    /** Abgewiesene Zeile erneut versuchen (z.B. nach vorübergehendem Rechteproblem). */
    suspend fun retry(localId: Long) {
        val row = db.researchOutboxDao().byId(localId) ?: return
        db.researchOutboxDao().retryWith(localId, row.payload)
        outbox.flush()
    }

    private suspend fun outcomeOf(localId: Long): CaptureOutcome {
        val row = db.researchOutboxDao().byId(localId) ?: return CaptureOutcome.Saved
        return when {
            row.status == ResearchOutboxEntity.STATUS_DUPLICATE -> CaptureOutcome.Duplicate(localId, row.note)
            row.status == ResearchOutboxEntity.STATUS_FAILED && row.step == ResearchOutboxEntity.STEP_CREATE -> {
                // Nicht angelegt: Zeile weg, das Formular zeigt den Fehler und bleibt offen.
                outbox.discard(localId)
                CaptureOutcome.Rejected(row.note ?: "")
            }
            // Angelegt, nur der Bild-Schritt scheiterte: die Liste zeigt die Zeile mit Hinweis.
            row.status == ResearchOutboxEntity.STATUS_FAILED -> CaptureOutcome.Saved
            row.step > ResearchOutboxEntity.STEP_CREATE -> CaptureOutcome.Saved
            else -> CaptureOutcome.Queued
        }
    }

    /**
     * Bild in den App-Speicher kopieren; über [MAX_IMAGE_BYTES] verkleinert als JPEG.
     * null = nicht lesbar; eine angefangene Kopie ist dann wieder weg.
     */
    private suspend fun copyImage(uri: Uri, mime: String?): Pair<String, String>? = withContext(Dispatchers.IO) {
        val file = File(File(appContext.filesDir, MEDIA_DIR).apply { mkdirs() }, UUID.randomUUID().toString())
        try {
            appContext.contentResolver.openInputStream(uri)!!.use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            check(file.length() > 0) { "leeres Bild" }
            var type = mime?.takeIf { it.startsWith("image/") }
                ?: appContext.contentResolver.getType(uri)?.takeIf { it.startsWith("image/") }
                ?: "image/jpeg"
            if (file.length() > MAX_IMAGE_BYTES && downscale(file)) type = "image/jpeg"
            file.absolutePath to type
        } catch (e: Exception) {
            file.delete()
            if (e is CancellationException) throw e
            null
        }
    }

    /** Auf höchstens [MAX_IMAGE_EDGE] px Kantenlänge verkleinern (Server-Limit 12 MB). */
    private fun downscale(file: File): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight).takeIf { it > 0 } ?: return false
        var sample = 1
        while (longest / (sample * 2) >= MAX_IMAGE_EDGE) sample *= 2
        val rotation = exifRotation(file)
        val decoded = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return false
        // Das neue JPEG trägt keine EXIF-Daten: die Drehung in die Pixel übernehmen, sonst
        // liegt ein Hochkant-Foto nach dem Verkleinern auf der Seite.
        val upright = if (rotation == 0f) decoded else Bitmap.createBitmap(
            decoded, 0, 0, decoded.width, decoded.height, Matrix().apply { postRotate(rotation) }, true,
        )
        file.outputStream().use { upright.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        if (upright !== decoded) upright.recycle()
        decoded.recycle()
        return true
    }

    private fun exifRotation(file: File): Float = try {
        when (ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
    } catch (e: IOException) {
        0f // kein EXIF (z.B. PNG)
    }

    companion object {
        /** Lokal erkannt: das geteilte/gewählte Bild liess sich nicht lesen. */
        const val CODE_IMAGE_UNREADABLE = "IMAGE_UNREADABLE"

        private const val MEDIA_DIR = "outbox-media"
        private const val MAX_IMAGE_BYTES = 10L * 1024 * 1024
        private const val MAX_IMAGE_EDGE = 3000
    }
}

/** Recherche-Liste; [truncated] = der Server kann nicht weiterblättern, ältere Items fehlen. */
data class ResearchList(val items: List<ResearchItemDto>, val truncated: Boolean)

/** Anzeige einer vorgemerkten Erfassung in der Recherche-Liste. */
data class QueuedResearch(
    val localId: Long,
    val title: String?,
    val url: String?,
    val note: String?,
    val hasImage: Boolean,
    /** [ResearchOutboxEntity.STATUS_PENDING]/[ResearchOutboxEntity.STATUS_DUPLICATE]/[ResearchOutboxEntity.STATUS_FAILED]. */
    val status: String,
    /** `error_code` bzw. Titel des bestehenden Fundstücks (Dublette). */
    val serverNote: String?,
    /** Schon angelegt, es fehlen nur Bild/Text-Nachladen. */
    val created: Boolean,
)

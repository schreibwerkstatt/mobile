package ch.schreibwerkstatt.mobile.data.repo

import ch.schreibwerkstatt.mobile.data.resultOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Letzte Kopie eines Abschnitts-Texts, den der Editor beim Verlassen nicht in die Queue
 * bekam. [baseUpdatedAt]/[baseHtml]/[ownSaveIds] halten fest, worauf er aufbaut (wie bei
 * [ch.schreibwerkstatt.mobile.data.db.PendingWriteEntity]); null = beim Sichern nicht lesbar.
 */
@Serializable
internal data class RescuedSave(
    val pageId: Long,
    val bookId: Long,
    val name: String? = null,
    val html: String,
    val savedAt: Long,
    val baseUpdatedAt: String? = null,
    val baseHtml: String? = null,
    val ownSaveIds: List<String> = emptyList(),
)

/** Text, der nur noch im Speicher der laufenden App liegt (weder Datenbank noch Datei). */
data class UnsecuredSave(val pageId: Long, val name: String?, val savedAt: Long)

/**
 * Notablage neben der Datenbank: eine Datei je Abschnitt in [dir]. Bewusst nicht Room — sie
 * wird gebraucht, wenn genau dort das Schreiben scheitert. Teil von [ContentRepository], das
 * die Einträge in die Schreib-Queue zurückführt; nicht direkt benutzen.
 */
internal class SaveRescue(private val dir: File) {
    data class Held(val save: RescuedSave, val stored: Boolean)

    private val json = Json { ignoreUnknownKeys = true }
    private val state by lazy { MutableStateFlow(readAll()) }

    val held: StateFlow<Map<Long, Held>> get() = state.asStateFlow()

    fun get(pageId: Long): RescuedSave? = state.value[pageId]?.save

    fun holds(pageId: Long): Boolean = pageId in state.value

    /** In die Datei schreiben (ganz oder gar nicht); false = nicht möglich, z.B. Speicher voll. */
    suspend fun write(save: RescuedSave): Boolean = withContext(Dispatchers.IO) {
        resultOf {
            dir.mkdirs()
            val tmp = File(dir, "${save.pageId}.tmp")
            try {
                FileOutputStream(tmp).use {
                    it.write(json.encodeToString(RescuedSave.serializer(), save).toByteArray())
                    it.fd.sync()
                }
                if (!tmp.renameTo(file(save.pageId))) throw IOException("rename")
            } finally {
                tmp.delete()
            }
        }.isSuccess
    }

    /** Als offen vormerken. Mit [stored] = false hält nur noch dieser Speicher den Text. */
    fun hold(save: RescuedSave, stored: Boolean) = state.update { it + (save.pageId to Held(save, stored)) }

    suspend fun remove(pageId: Long) {
        withContext(Dispatchers.IO) { file(pageId).delete() }
        state.update { it - pageId }
    }

    suspend fun clear() {
        withContext(Dispatchers.IO) { dir.deleteRecursively() }
        state.value = emptyMap()
    }

    private fun file(pageId: Long) = File(dir, "$pageId$SUFFIX")

    private fun readAll(): Map<Long, Held> =
        dir.listFiles().orEmpty().filter { it.name.endsWith(SUFFIX) }.mapNotNull { f ->
            runCatching { json.decodeFromString(RescuedSave.serializer(), f.readText()) }.getOrNull()
        }.associate { it.pageId to Held(it, stored = true) }

    private companion object {
        const val SUFFIX = ".json"
    }
}

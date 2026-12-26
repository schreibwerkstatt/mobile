package ch.schreibwerkstatt.mobile.editor

import android.util.Log
import android.webkit.JavascriptInterface
import ch.schreibwerkstatt.mobile.BuildConfig
import ch.schreibwerkstatt.mobile.data.db.PageEntity
import ch.schreibwerkstatt.mobile.data.repo.ContentRepository
import ch.schreibwerkstatt.mobile.data.repo.SaveResult
import ch.schreibwerkstatt.mobile.data.resultOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

/**
 * JS↔native Brücke für den eingebetteten Focus-Editor. Wird unter dem Namen
 * `SWHost` in die WebView injiziert (siehe host.html). Die Methoden laufen auf
 * einem Binder-Thread; Ergebnisse werden asynchron über
 * `window.__sw.resolve/reject` (per [evalJs], auf dem UI-Thread) zurückgereicht.
 *
 * Lade-/Speicher-Calls gehen über das [ContentRepository] (geteilter Room-Cache),
 * NICHT direkt gegen den Server.
 *
 * Speichern läuft bewusst im [saveScope] (App-Scope), nicht im an die WebView/das
 * ViewModel gebundenen [scope]: Sobald der Editor einen Save an die Bridge übergibt,
 * muss er auch dann durchlaufen, wenn die WebView gerade abgeräumt und das
 * EditorViewModel gecancelt wird (Schliessen/Navigieren). Quittiert wird er, sobald er
 * lokal in Cache und Queue liegt; der Netz-Flush läuft danach weiter. Der Editor hält
 * weitere Saves zurück, bis der laufende quittiert ist — hinge die Quittung am Netz,
 * bliebe das inzwischen Getippte nur in der WebView.
 */
class EditorBridge(
    private val repo: ContentRepository,
    private val scope: CoroutineScope,
    private val saveScope: CoroutineScope,
    private val pageId: Long,
    private val bookId: Long,
    /**
     * Führt JS auf dem UI-Thread in GENAU der WebView dieser Bridge aus — auch noch,
     * nachdem sie die Komposition verlassen hat ([saveBeforeClose]).
     */
    private val evalJs: (String) -> Unit,
    /** Native UI-Events (Snackbar etc.). */
    private val onEvent: (EditorEvent) -> Unit,
    /**
     * Aktivitäts-Signal aus dem contenteditable (`input`, in host.html debounced).
     * Setzt die Idle-Uhr des Schreibzeit-Trackers zurück. Läuft auf einem Binder-Thread.
     */
    private val onActivity: () -> Unit = {},
    /** Dark-Mode-Wunsch (folgt isSystemInDarkTheme); steuert `data-theme` in der WebView. */
    private val darkTheme: Boolean,
    /**
     * Rechtschreibprüfung über den Server-Proxy. null = Feature nicht verdrahtet
     * (`ltCheck`/`ltAddWord` rejecten dann); das An/Aus steuert host.html über
     * `window.__sw.setSpellcheck`.
     */
    private val spellcheck: SpellcheckClient? = null,
    /**
     * Übersetzungen für die Spellcheck-UI im WebView (Badge/Popover). Kommen aus
     * den `@string/`-Ressourcen, damit auch der WebView-Teil lokalisiert bleibt;
     * Schlüssel = i18n-Keys des Controllers (`spellcheck.status.*` etc.).
     */
    private val spellcheckStrings: Map<String, String> = emptyMap(),
    /** App-Sprache (BCP-47) für `<html lang>` in host.html. */
    private val uiLanguage: String = "de",
) {
    private val json = Json { explicitNulls = false }

    private companion object {
        const val TAG = "EditorBridge"

        /**
         * Obergrenze für [saveBeforeClose]. Nur Notausgang (JS hängt, Renderer tot): der
         * lokale Save braucht Millisekunden, aufs Netz wird nicht gewartet.
         */
        const val CLOSE_SAVE_TIMEOUT_MS = 5_000L
    }

    @Serializable
    private data class BridgePage(val id: Long, val name: String?, val html: String?)

    /** Saves zwischen Übergabe an die Bridge und Ergebnis — solange bietet [pullIntoEditor] nichts an. */
    private val savesInFlight = AtomicInteger(0)

    /** Server-Stempel des Pull-Stands, dessen Antwort noch aussteht oder der eingespielt ist. */
    @Volatile private var lastOffered: String? = null

    /** Angebotene Pull-Stände bis zur Antwort aus host.html ([pulledApplied]). */
    private val offered = ConcurrentHashMap<String, PageEntity>()

    @Serializable
    private data class SavePayload(val id: Long? = null, val name: String? = null, val html: String = "")

    @JavascriptInterface
    fun loadPage(reqId: String) {
        scope.launch {
            repo.loadPage(pageId, bookId)
                .onSuccess { p ->
                    val payload = json.encodeToString(
                        BridgePage.serializer(),
                        BridgePage(p.id, p.name, p.html ?: "<p><br></p>")
                    )
                    evalJs("window.__sw.resolve('${reqId.esc()}', ${jsString(payload)});")
                }
                .onFailure { e ->
                    evalJs("window.__sw.reject('${reqId.esc()}', ${jsString(e.message ?: "load failed")});")
                }
        }
    }

    @JavascriptInterface
    fun savePage(reqId: String, payloadJson: String) {
        savesInFlight.incrementAndGet()
        // App-Scope: überlebt das Abräumen von WebView/EditorViewModel beim
        // Schliessen/Navigieren, damit ein angestossener Save nie verloren geht.
        saveScope.launch {
            try { save(reqId, payloadJson) } finally { savesInFlight.decrementAndGet() }
        }
    }

    private suspend fun save(reqId: String, payloadJson: String) {
        val payload = runCatching { json.decodeFromString(SavePayload.serializer(), payloadJson) }.getOrNull()
        if (payload == null) {
            evalJs("window.__sw.reject('${reqId.esc()}', 'bad payload');")
            return
        }
        // Beim Abschnittswechsel sichert der Editor den verlassenen, nicht den offenen Abschnitt.
        val target = payload.id ?: pageId
        val localId = try {
            repo.queueSave(target, bookId, payload.html)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nicht einmal lokal gesichert (z.B. Speicher voll): Der Editor bleibt dirty
            // und versucht es erneut.
            evalJs("window.__sw.reject('${reqId.esc()}', ${jsString(e.message ?: "save failed")});")
            onEvent(EditorEvent.Error(e.message ?: e.javaClass.simpleName))
            return
        }
        evalJs("window.__sw.resolve('${reqId.esc()}', null);")
        push(target, localId)
    }

    /** Netz-Flush; gemeldet wird nur, was den Abschnitt dieses Screens betrifft. */
    private suspend fun push(target: Long, localId: Long) {
        // Lokal liegt der Text schon; ein Fehler hier verschiebt nur den Versand.
        val result = resultOf { repo.pushSave(localId) }.getOrDefault(SaveResult.Queued)
        if (target == pageId) report(result)
    }

    @Serializable
    private data class SaveFailedPayload(val pageId: Long, val name: String? = null, val html: String)

    /**
     * Der letzte Save eines Abschnitts ist gescheitert, während der Editor ihn verliess
     * (`handle.onSaveFailed`, Bundles ab api 22): [payloadJson] trägt die letzte Kopie des
     * Texts und den verlassenen Abschnitt. Im App-Scope, weil die WebView gerade abgeräumt wird.
     */
    @JavascriptInterface
    fun saveFailed(payloadJson: String) {
        val payload = runCatching { json.decodeFromString(SaveFailedPayload.serializer(), payloadJson) }
            .getOrElse { e -> onEvent(EditorEvent.Error(e.message ?: "bad payload")); return }
        saveScope.launch {
            repo.rescueSave(payload.pageId, bookId, payload.name, payload.html)
                ?.let { localId -> push(payload.pageId, localId) }
        }
    }

    /** Ausgang des Netz-Flushs an UI und Editor melden. */
    private fun report(res: SaveResult) {
        when (res) {
            is SaveResult.Saved -> {
                onEvent(EditorEvent.Saved)
                if (res.merged) {
                    // Server hat fremde Änderungen eingearbeitet: wie einen frischen
                    // Server-Stand still einspielen. host.html tut das nur, wenn seit
                    // dem Absenden nicht weitergetippt wurde (sonst mergt der nächste
                    // Save erneut auf dem Server).
                    val out = json.encodeToString(
                        BridgePage.serializer(),
                        BridgePage(res.page.id, res.page.name, res.page.html)
                    )
                    evalJs("window.__sw && window.__sw.applyServerPage(${jsString(out)});")
                    onEvent(EditorEvent.Merged)
                }
            }
            SaveResult.Queued -> onEvent(EditorEvent.SavedOffline)
            SaveResult.Superseded -> Unit // der neuere Save meldet sich selbst
            is SaveResult.Conflict -> onEvent(EditorEvent.Conflict(res.serverEditorName, res.serverUpdatedAt))
            is SaveResult.Locked -> onEvent(EditorEvent.Locked(res.lockedByEmail))
            is SaveResult.Rejected -> onEvent(EditorEvent.Rejected(res.code))
        }
    }

    /** Wartende [saveBeforeClose]-Aufrufe, je Token. */
    private val closing = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /**
     * Letzter Save, bevor die WebView abgeräumt wird. Kehrt zurück, wenn der Editor alles
     * Getippte lokal gesichert hat — inklusive des Folge-Saves, falls gerade noch einer
     * lief — oder nichts zu sichern war. Erst danach darf `destroy()` folgen.
     */
    suspend fun saveBeforeClose() {
        val token = UUID.randomUUID().toString()
        val settled = CompletableDeferred<Unit>()
        closing[token] = settled
        try {
            evalJs("window.__sw ? window.__sw.saveAndSettle('$token') : window.SWHost.saveSettled('$token');")
            withTimeoutOrNull(CLOSE_SAVE_TIMEOUT_MS) { settled.await() }
        } finally {
            closing.remove(token)
        }
    }

    /** Antwort aus host.html auf [saveBeforeClose]. */
    @JavascriptInterface
    fun saveSettled(token: String) {
        closing[token]?.complete(Unit)
    }

    /**
     * Sync-Pull in den offenen Editor: neueren Server-Stand dieses Abschnitts holen
     * und host.html anbieten (`window.__sw.applyPulledPage` → `replaceContent`).
     * Cache und Basis zieht erst [pulledApplied] nach, wenn der Editor ihn
     * tatsächlich eingespielt hat; lehnt er ab (es wurde weitergetippt oder die
     * Tastatur komponiert), mergt der nächste Save auf dem Server oder der nächste Takt
     * bietet den Stand erneut an. Während eines Saves wird nichts angeboten.
     */
    suspend fun pullIntoEditor() {
        if (savesInFlight.get() > 0) return
        val page = repo.serverUpdateForEditor(pageId, bookId) ?: return
        if (page.updatedAt == lastOffered || savesInFlight.get() > 0) return
        lastOffered = page.updatedAt
        val token = UUID.randomUUID().toString()
        offered[token] = page
        val out = json.encodeToString(BridgePage.serializer(), BridgePage(page.id, page.name, page.html))
        evalJs("window.__sw && window.__sw.applyPulledPage(${jsString(out)}, '$token');")
    }

    /** Antwort aus host.html auf [pullIntoEditor]: eingespielt oder abgelehnt. */
    @JavascriptInterface
    fun pulledApplied(token: String, applied: Boolean) {
        val page = offered.remove(token) ?: return
        if (!applied) {
            // Auch eine laufende Tastatur-Komposition lehnt ab, ohne dass getippt wurde und
            // ein Save folgte: im nächsten Takt nochmals anbieten.
            lastOffered = null
            return
        }
        scope.launch {
            if (repo.adoptServerPage(page)) onEvent(EditorEvent.Pulled)
        }
    }

    @Serializable
    private data class LtCheckPayload(val text: String = "", val language: String? = null)

    @Serializable
    private data class LtAddWordPayload(val word: String = "", val lang: String? = null)

    @Serializable
    private data class LtAddWordResult(val ok: Boolean)

    /**
     * Rechtschreibprüfung: Text aus dem Editor → `POST /languagetool/check` (mit
     * Auth-Header, gegen die echte Server-Basis-URL). Buch/Seite kennt die Bridge
     * selbst — JS schickt nur den Text, damit die Prüfung nicht an einer fremden
     * Seiten-ID hängen kann. Aufgelöst wird der rohe JSON-Body der Antwort
     * (`{ matches: […] }` bzw. `{ disabled: true }`).
     */
    @JavascriptInterface
    fun ltCheck(reqId: String, payloadJson: String) {
        val client = spellcheck ?: run {
            evalJs("window.__sw.reject('${reqId.esc()}', 'spellcheck unavailable');")
            return
        }
        scope.launch {
            val payload = runCatching { json.decodeFromString(LtCheckPayload.serializer(), payloadJson) }.getOrNull()
            if (payload == null) {
                evalJs("window.__sw.reject('${reqId.esc()}', 'bad payload');")
                return@launch
            }
            client.check(payload.text, payload.language, bookId, pageId)
                .onSuccess { body -> evalJs("window.__sw.resolve('${reqId.esc()}', ${jsString(body)});") }
                .onFailure { e ->
                    evalJs("window.__sw.reject('${reqId.esc()}', ${jsString(e.message ?: "lt failed")});")
                }
        }
    }

    /** „Zum Wörterbuch" aus dem Spellcheck-Popover → `POST /dictionary`. */
    @JavascriptInterface
    fun ltAddWord(reqId: String, payloadJson: String) {
        val client = spellcheck ?: run {
            evalJs("window.__sw.reject('${reqId.esc()}', 'spellcheck unavailable');")
            return
        }
        scope.launch {
            val payload = runCatching { json.decodeFromString(LtAddWordPayload.serializer(), payloadJson) }.getOrNull()
            if (payload == null || payload.word.isBlank()) {
                evalJs("window.__sw.reject('${reqId.esc()}', 'bad payload');")
                return@launch
            }
            val ok = client.addWord(payload.word, payload.lang).getOrDefault(false)
            val out = json.encodeToString(LtAddWordResult.serializer(), LtAddWordResult(ok))
            evalJs("window.__sw.resolve('${reqId.esc()}', ${jsString(out)});")
        }
    }

    /** i18n-Map der Spellcheck-UI (Badge/Popover) als JSON — synchroner Boot-Call. */
    @JavascriptInterface
    fun spellcheckStrings(): String =
        json.encodeToString(
            MapSerializer(String.serializer(), String.serializer()),
            spellcheckStrings,
        )

    /** Synchroner Boot-Call aus host.html: setzt `data-theme` ohne Hell-Flash. */
    @JavascriptInterface
    fun prefersDark(): Boolean = darkTheme

    /** Synchroner Boot-Call aus host.html: Dokumentsprache (`<html lang>`) = App-Sprache. */
    @JavascriptInterface
    fun uiLanguage(): String = uiLanguage

    @JavascriptInterface
    fun onReady() = onEvent(EditorEvent.Ready)

    /** Tipp-Aktivität im Editor (debounced) — Idle-Uhr des Schreibzeit-Trackers zurücksetzen. */
    @JavascriptInterface
    fun notifyActivity() = onActivity()

    /** Fehler aus host.html; vor `onReady` heisst das: der Editor ist nicht gestartet. */
    @JavascriptInterface
    fun notifyError(msg: String) = onEvent(EditorEvent.Error(msg))

    @JavascriptInterface
    fun log(msg: String) {
        // Editor-interne JS-Logs nur in Debug-Builds nach Logcat spiegeln —
        // in Release bleibt die WebView still (keine PII/Inhalte ins Log).
        if (BuildConfig.DEBUG) Log.d(TAG, msg)
    }

    /** JS-/JSON-String-Literal (Quoting/Escaping) für die evaluateJavascript-Einbettung. */
    private fun jsString(value: String): String = json.encodeToString(String.serializer(), value)

    private fun String.esc(): String = replace("\\", "\\\\").replace("'", "\\'")
}

sealed interface EditorEvent {
    data object Ready : EditorEvent
    /** Save am Server gelandet (auch zusammengeführt; dann folgt [Merged]). */
    data object Saved : EditorEvent
    data object SavedOffline : EditorEvent
    /** Save gelandet, der Server hat ihn mit einem fremden Stand zusammengeführt. */
    data object Merged : EditorEvent
    /** Neuerer Server-Stand (anderes Gerät) in den offenen Editor übernommen. */
    data object Pulled : EditorEvent
    data class Conflict(val serverEditorName: String?, val serverUpdatedAt: String?) : EditorEvent
    data class Locked(val lockedByEmail: String?) : EditorEvent
    /** Vom Server dauerhaft abgelehnt; der Text liegt nur auf diesem Gerät. */
    data class Rejected(val code: String) : EditorEvent
    data class Error(val message: String) : EditorEvent
}

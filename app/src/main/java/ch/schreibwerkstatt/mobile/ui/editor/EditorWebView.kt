package ch.schreibwerkstatt.mobile.ui.editor

import ch.schreibwerkstatt.mobile.data.quietly
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import ch.schreibwerkstatt.mobile.editor.EditorBridge
import java.io.File

private const val APP_ORIGIN = "https://appassets.androidplatform.net"
private const val APP_ORIGIN_HOST = "appassets.androidplatform.net"

/**
 * JS-Kanal zu genau einer Editor-WebView, von jedem Thread aufrufbar. Läuft über den
 * Main-Handler statt über [WebView.post]: Aus der Komposition gelöst, stellt eine View
 * ihre `post`-Aufträge zurück, bis sie wieder angehängt wird — also nie. Der Schliess-Save
 * bekäme dann keine Antwort mehr.
 */
internal class EditorWebHandle {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var webView: WebView? = null
    @Volatile private var alive = true

    fun attach(view: WebView) { webView = view }

    fun evalJs(js: String) {
        main.post { if (alive) webView?.evaluateJavascript(js, null) }
    }

    /** Renderer tot: kein JS mehr. Abgeräumt wird die View trotzdem noch ([destroy]). */
    fun rendererGone() { alive = false }

    /** Nur auf dem Main-Thread. */
    fun destroy() {
        webView?.destroy()
        webView = null
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun EditorWebView(
    bundleDir: File,
    // Konkreter Typ (nicht Any): nur so erkennt Lint die @JavascriptInterface-
    // Methoden der Bridge (sonst JavascriptInterface-Error beim addJavascriptInterface).
    bridge: EditorBridge,
    darkTheme: Boolean,
    onWebViewCreated: (WebView) -> Unit,
    /** Renderer-Prozess weg; die WebView ist tot und muss ersetzt werden. */
    onRendererGone: () -> Unit,
    /** WebView verlässt die Komposition (lebend): Schliess-Save + destroy(). */
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    // Diese WebView hat ihren Renderer verloren → beim Abräumen kein Save-Versuch
    // mehr (JS läuft nicht mehr), nur destroy().
    val rendererGone = remember { booleanArrayOf(false) }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        onRelease = { wv ->
            if (rendererGone[0]) wv.destroy() else onClose()
        },
        factory = {
            // Asset-Loader: Bundle-Verzeichnis an Origin-Root mappen, damit relative
            // Imports (./js/…) und /icons.svg same-origin auflösen.
            val assetLoader = WebViewAssetLoader.Builder()
                .addPathHandler("/", WebViewAssetLoader.InternalStoragePathHandler(context, bundleDir))
                .build()

            WebView(context).apply {
                // WebView-Hintergrund passend zum Theme, damit beim Laden kein
                // weisser Blitz vor dem CSS-Inject aufscheint (Navy = Dark-BG).
                setBackgroundColor(if (darkTheme) 0xFF1A1F3A.toInt() else 0xFFFAF7F2.toInt())
                // Gescrollt wird ausschliesslich der Editor-Container im Dokument
                // (`.focus-editor__content`); das Dokument selbst ist auf
                // Viewport-Höhe fixiert. Der Overscroll-Effekt der WebView kann
                // hier also nur noch als Glow/Stretch am Rand aufblitzen, wenn der
                // Typewriter-Scroll gegen den Anschlag fährt — abschalten.
                overScrollMode = WebView.OVER_SCROLL_NEVER
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView, request: WebResourceRequest,
                    ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

                    // Navigation ausserhalb des App-Origins unterbinden. Die SWHost-Bridge
                    // (loadPage/savePage) bleibt sonst für jede Seite verfügbar, zu der die
                    // WebView navigiert — nur der eigene appassets-Origin (Bundle/host.html)
                    // darf sie steuern. Echte http(s)-Links im Inhalt gehen in den
                    // System-Browser statt in der App-WebView zu öffnen.
                    override fun shouldOverrideUrlLoading(
                        view: WebView, request: WebResourceRequest,
                    ): Boolean {
                        val url = request.url
                        if (url.scheme == "https" && url.host == APP_ORIGIN_HOST) return false
                        if (url.scheme == "https" || url.scheme == "http") {
                            quietly {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                        return true // alles Übrige blockieren
                    }

                    // Renderer abgestürzt bzw. vom System beendet (Speicherdruck): ohne
                    // diesen Override beendet Android die ganze App. `true` = wir räumen
                    // auf — die tote WebView wird nicht mehr angefasst, der Screen baut
                    // über `key()` eine neue auf (siehe onRendererGone).
                    override fun onRenderProcessGone(
                        view: WebView, detail: RenderProcessGoneDetail,
                    ): Boolean {
                        if (!rendererGone[0]) {
                            rendererGone[0] = true
                            onRendererGone()
                        }
                        return true
                    }
                }
                // Bridge injizieren (Name muss zu host.html passen: SWHost).
                addJavascriptInterface(bridge, "SWHost")
                onWebViewCreated(this)
                loadUrl("$APP_ORIGIN/host.html")
            }
        },
    )
}

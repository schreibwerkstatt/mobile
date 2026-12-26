package ch.schreibwerkstatt.mobile.data.net

import ch.schreibwerkstatt.mobile.data.net.dto.ConfigDto
import ch.schreibwerkstatt.mobile.data.prefs.TokenStore
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/**
 * Baut Retrofit-Clients gegen die (zur Laufzeit variable) Server-Basis-URL.
 * Cached pro Basis-URL — koppelt der Nutzer mit einem anderen Server, wird neu gebaut.
 * Auch das Pairing prüft sein Token hierüber ([verifyToken]).
 */
open class NetworkClient(
    private val tokenStore: TokenStore,
    private val debug: Boolean,
) {
    private val json = ApiJson

    @Volatile private var cachedBaseUrl: String? = null
    @Volatile private var cachedRetrofit: Retrofit? = null

    private fun okHttp(auth: AuthInterceptor): OkHttpClient {
        val builder = BaseHttpClient.newBuilder()
            .addInterceptor(auth)
            .readTimeout(45, TimeUnit.SECONDS)   // STT-Cold-Start grosszügig
            .writeTimeout(45, TimeUnit.SECONDS)
        if (debug) {
            builder.addInterceptor(HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.BASIC
            })
        }
        return builder.build()
    }

    @Synchronized
    private fun retrofitFor(baseUrl: String): Retrofit {
        val normalized = baseUrl.trimEnd('/') + "/"
        cachedRetrofit?.let { if (cachedBaseUrl == normalized) return it }
        val contentType = "application/json".toMediaType()
        val retrofit = Retrofit.Builder()
            .baseUrl(normalized)
            .client(okHttp(AuthInterceptor(tokenStore::token, tokenStore::clear)))
            .addConverterFactory(json.asConverterFactory(contentType))
            .build()
        cachedBaseUrl = normalized
        cachedRetrofit = retrofit
        return retrofit
    }

    // open: Tests überschreiben diese Factories, um die Retrofit-APIs durch Fakes
    // zu ersetzen (siehe SyncEngineTest / ContentRepositorySaveTest).
    open fun content(baseUrl: String): ContentApi = retrofitFor(baseUrl).create(ContentApi::class.java)
    open fun stt(baseUrl: String): SttApi = retrofitFor(baseUrl).create(SttApi::class.java)
    open fun config(baseUrl: String): ConfigApi = retrofitFor(baseUrl).create(ConfigApi::class.java)
    open fun research(baseUrl: String): ResearchApi = retrofitFor(baseUrl).create(ResearchApi::class.java)
    open fun ideen(baseUrl: String): IdeenApi = retrofitFor(baseUrl).create(IdeenApi::class.java)
    open fun languagetool(baseUrl: String): LanguageToolApi = retrofitFor(baseUrl).create(LanguageToolApi::class.java)

    /**
     * Prüft im Pairing ein manuell eingegebenes Device-Token gegen `GET …/config`
     * (liegt hinter dem Auth-Guard). Der eigene [AuthInterceptor] trägt das Token aus dem
     * Formular statt aus dem [TokenStore], weil es erst nach erfolgreicher Prüfung abgelegt
     * wird; ein 401 verwirft hier also nichts. Wirft nie: Eine unbrauchbare Adresse oder
     * ein Token mit unerlaubten Zeichen ist [VerifyResult.Failed].
     */
    suspend fun verifyToken(baseUrl: String, token: String): VerifyResult = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(baseUrl.trimEnd('/') + "/config").build()
            okHttp(AuthInterceptor(token = { token }, onUnauthorized = {})).newCall(request).execute().use { resp ->
                when {
                    resp.isSuccessful -> VerifyResult.Ok(
                        // Nur Beiwerk: ohne lesbares Konto fragt das Pairing nach.
                        runCatching { json.decodeFromString(ConfigDto.serializer(), resp.body.string()) }
                            .getOrNull()?.user?.email?.takeIf { it.isNotBlank() }
                    )
                    resp.code == 401 -> VerifyResult.Unauthorized
                    else -> VerifyResult.Failed("HTTP ${resp.code}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            VerifyResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }
}

/**
 * Die eine Json-Konfiguration der Server-API (Retrofit-Converter, Fehler-Bodys). Die
 * Contract-Tests dekodieren die Server-Fixtures mit genau dieser Instanz.
 */
internal val ApiJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
}

sealed interface VerifyResult {
    /** [account] = Adresse des Kontos, zu dem das Token gehört; null, wenn der Server sie nicht nennt. */
    data class Ok(val account: String?) : VerifyResult
    object Unauthorized : VerifyResult
    data class Failed(val message: String) : VerifyResult
}

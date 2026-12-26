package ch.schreibwerkstatt.mobile.ui.editor

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import ch.schreibwerkstatt.mobile.audio.DictationController
import ch.schreibwerkstatt.mobile.bundle.BundleManager
import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.db.PageEntity
import ch.schreibwerkstatt.mobile.data.net.dto.PageDto
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import ch.schreibwerkstatt.mobile.data.repo.ContentRepository
import ch.schreibwerkstatt.mobile.data.repo.FakeContentApi
import ch.schreibwerkstatt.mobile.data.repo.FakeNetworkClient
import ch.schreibwerkstatt.mobile.editor.SpellcheckClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response

/** Konflikt-Zustand des Editors: bleibt bis zur Lösung sichtbar, verschwindet aber mit ihr. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class EditorConflictStateTest {
    private lateinit var db: AppDatabase
    private lateinit var api: FakeContentApi
    private lateinit var vm: EditorViewModel
    private val scope = CoroutineScope(Dispatchers.IO + Job())

    @Before fun setUp() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        api = FakeContentApi()
        api.pageResponder = { PageDto(id = it, html = "<p>fremd</p>", updated_at = "t9") }
        val settings = SettingsStore(ctx).apply { setServerBaseUrl("http://127.0.0.1:1") }
        val net = FakeNetworkClient(ctx, api)
        db.pageDao().upsert(PageEntity(id = 10, bookId = 1, name = "S", html = "<p>alt</p>", updatedAt = "t0", dirty = false))
        vm = EditorViewModel(
            repo = ContentRepository(db, net, settings, java.io.File(ctx.filesDir, "rescue")),
            bundleManager = BundleManager(ctx, token = { null }, onUnauthorized = {}),
            network = net, settings = settings,
            recorder = DictationController(ctx, net, settings),
            spellcheck = SpellcheckClient(net, settings),
            appScope = scope, bookId = 1, pageId = 10,
        )
    }

    @After fun tearDown() {
        scope.cancel(); db.close(); Dispatchers.resetMain()
    }

    private suspend fun await(cond: (EditorUiState) -> Boolean) = withTimeout(5_000) { vm.state.first(cond) }

    @Test fun `conflict survives closing its dialog and clears with the next successful save`() = runBlocking {
        val bridge = vm.newBridge({}, false, emptyMap(), "de")
        api.savePageResponder = { FakeContentApi.error(409, """{"error_code":"PAGE_CONFLICT","server_editor_name":"Anna"}""") }
        bridge.savePage("r1", """{"html":"<p>eins</p>"}""")

        val c = await { it.conflict?.preview is ConflictPreviewUi.Ready }.conflict!!
        assertEquals("Anna", c.serverEditorName)
        assertEquals(ConflictPreviewUi.Ready("eins", "fremd"), c.preview)

        vm.dismissConflict()
        assertFalse(vm.state.value.conflict!!.dialogOpen)
        vm.reopenConflict()

        api.savePageResponder = { req -> Response.success(PageDto(id = 10, html = req.html, updated_at = "t10")) }
        bridge.savePage("r2", """{"html":"<p>zwei</p>"}""")
        await { it.conflict == null }
        Unit
    }
}

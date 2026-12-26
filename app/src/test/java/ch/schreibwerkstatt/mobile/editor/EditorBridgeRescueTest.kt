package ch.schreibwerkstatt.mobile.editor

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.db.PageEntity
import ch.schreibwerkstatt.mobile.data.net.dto.PageDto
import ch.schreibwerkstatt.mobile.data.net.dto.SyncPageDto
import ch.schreibwerkstatt.mobile.data.net.dto.SyncResponse
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import ch.schreibwerkstatt.mobile.data.repo.ContentRepository
import ch.schreibwerkstatt.mobile.data.repo.FakeContentApi
import ch.schreibwerkstatt.mobile.data.repo.FakeNetworkClient
import ch.schreibwerkstatt.mobile.data.repo.UNKNOWN_BASE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * `handle.onSaveFailed`: Der letzte Save eines verlassenen Abschnitts scheitert. Sein Text
 * bleibt unter SEINER ID erhalten, der offene Abschnitt unberührt, und der spätere Push
 * überschreibt keinen neueren Server-Stand.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class EditorBridgeRescueTest {
    private lateinit var ctx: Context
    private lateinit var db: AppDatabase
    private lateinit var api: FakeContentApi
    private lateinit var settings: SettingsStore
    private lateinit var dir: File
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val js = LinkedBlockingQueue<String>()

    private val old = 10L
    private val open = 11L

    @Before fun setUp() = runBlocking {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        api = FakeContentApi().apply { savePageResponder = { throw IOException("offline") } }
        settings = SettingsStore(ctx).apply { setServerBaseUrl("http://test") }
        dir = File(ctx.filesDir, "rescue")
        for (id in listOf(old, open)) db.pageDao().upsert(
            PageEntity(id = id, bookId = 1, name = "S$id", html = "<p>alt $id</p>", updatedAt = "t0",
                dirty = false, baseHtml = "<p>alt $id</p>")
        )
    }

    @After fun tearDown() {
        // Abwarten: Ein noch laufender DB-Zugriff scheiterte sonst an der geschlossenen Datenbank.
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    private fun repo(rescueDir: File = dir) = ContentRepository(db, FakeNetworkClient(ctx, api), settings, rescueDir)

    /** Bridge des Abschnitts, der jetzt offen ist. */
    private fun bridge(repo: ContentRepository) = EditorBridge(
        repo = repo, scope = scope, saveScope = scope, pageId = open, bookId = 1,
        evalJs = { js.put(it) }, onEvent = {}, darkTheme = false,
    )

    private fun breakQueue() = db.openHelper.writableDatabase.execSQL(
        "CREATE TRIGGER full BEFORE INSERT ON pending_writes BEGIN SELECT RAISE(ABORT, 'full'); END"
    )

    private fun repairQueue() = db.openHelper.writableDatabase.execSQL("DROP TRIGGER full")

    /** Ablauf aus dem Bundle: savePage(alt) lehnt ab, danach kommt das Ereignis mit dem Text. */
    private fun leaveWithFailingSave(repo: ContentRepository) {
        val b = bridge(repo)
        b.savePage("r1", """{"id":$old,"name":"S10","html":"<p>neu</p>"}""")
        assertTrue(js.poll(5, TimeUnit.SECONDS)!!.contains("reject('r1'"))
        b.saveFailed("""{"pageId":$old,"name":"S10","html":"<p>neu</p>"}""")
    }

    private suspend fun awaitUnsynced(repo: ContentRepository, n: Int) =
        withTimeout(5_000) { repo.observeUnsynced().first { it == n } }

    @Test fun `text of the left section survives a restart and the open one stays untouched`() = runBlocking {
        breakQueue()
        val first = repo()
        leaveWithFailingSave(first)
        awaitUnsynced(first, 1)
        assertEquals("<p>alt $old</p>", db.pageDao().byId(old)!!.html)
        assertTrue(first.unsecuredSaves.first().isEmpty())

        // Auch ohne Datenbank sieht der Nutzer beim Wiederöffnen seinen Text.
        assertEquals("<p>neu</p>", first.loadPage(old, 1).getOrThrow().html)

        repairQueue()
        val restarted = repo()
        assertEquals("<p>neu</p>", restarted.loadPage(old, 1).getOrThrow().html)
        assertEquals("<p>neu</p>", db.pendingWriteDao().latestForPage(old)!!.html)
        assertTrue(dir.listFiles().orEmpty().isEmpty())

        val other = db.pageDao().byId(open)!!
        assertEquals("<p>alt $open</p>", other.html)
        assertFalse(other.dirty)
        assertNull(db.pendingWriteDao().latestForPage(open))
    }

    @Test fun `later push carries the original base although the server moved on`() = runBlocking {
        breakQueue()
        val repo = repo()
        leaveWithFailingSave(repo)
        awaitUnsynced(repo, 1)
        api.syncQueue += SyncResponse(
            now = "now", has_more = false,
            pages = listOf(SyncPageDto(page_id = old, page_name = "S10", chapter_id = null,
                updated_at = "t9", html = "<p>fremd</p>")),
        )
        repo.syncBook(1).getOrThrow()
        assertEquals("t0", db.pageDao().byId(old)!!.updatedAt)

        repairQueue()
        api.savePageResponder = { FakeContentApi.error(409, """{"error_code":"PAGE_CONFLICT"}""") }
        repo.flushPending()

        assertEquals("<p>neu</p>", api.lastSaveRequest!!.html)
        assertEquals("t0", api.lastSaveRequest!!.expected_updated_at)
        assertEquals("<p>alt $old</p>", api.lastSaveRequest!!.base_html)
        assertEquals("<p>neu</p>", repo.openConflict(old)!!.html)
    }

    @Test fun `without a known base the push can only end in a conflict`() = runBlocking {
        db.pageDao().delete(old)
        repo().rescueSave(old, 1, "S10", "<p>neu</p>")
        assertEquals(UNKNOWN_BASE, db.pendingWriteDao().latestForPage(old)!!.baseUpdatedAt)
    }

    @Test fun `a newer save replaces the rescued text`() = runBlocking {
        breakQueue()
        val repo = repo()
        repo.rescueSave(old, 1, null, "<p>neu</p>")
        repairQueue()
        repo.queueSave(old, 1, "<p>neu und weiter</p>")
        repo.recoverRescued()
        assertEquals("<p>neu und weiter</p>", db.pageDao().byId(old)!!.html)
        assertEquals(1, repo.unsyncedCount())
    }

    @Test fun `user is told when nothing can be stored and a retry clears it`() = runBlocking {
        breakQueue()
        val blocked = File(ctx.filesDir, "belegt").apply { writeText("x") }
        val repo = repo(File(blocked, "rescue"))
        leaveWithFailingSave(repo)
        val told = withTimeout(5_000) { repo.unsecuredSaves.first { it.isNotEmpty() } }.single()
        assertEquals(old, told.pageId)
        assertEquals("<p>neu</p>", repo.loadPage(old, 1).getOrThrow().html)

        blocked.delete()
        repo.recoverRescued()
        assertTrue(repo.unsecuredSaves.first().isEmpty())
        assertEquals("<p>neu</p>", repo(File(blocked, "rescue")).loadPage(old, 1).getOrThrow().html)
    }

    @Test fun `declined server version is offered again`() = runBlocking {
        api.pageResponder = { PageDto(id = it, html = "<p>fremd</p>", updated_at = "t1") }
        val b = bridge(repo())
        repeat(2) {
            b.pullIntoEditor()
            val token = Regex("""'([0-9a-f-]{36})'\)""").find(js.poll(5, TimeUnit.SECONDS)!!)!!.groupValues[1]
            b.pulledApplied(token, applied = false)
        }
    }
}

package ch.schreibwerkstatt.mobile.data.repo

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.db.PageEntity
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Inhaltssuche: Umlaute in jeder Schreibung und Wörter mit Satzzeichen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ContentSearchTest {
    private lateinit var db: AppDatabase
    private lateinit var repo: ContentRepository

    @Before fun setUp() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = ContentRepository(db, FakeNetworkClient(ctx, FakeContentApi()), SettingsStore(ctx), java.io.File(ctx.filesDir, "rescue"))
        db.pageDao().upsert(PageEntity(id = 1, bookId = 1, name = "A", plain = "Der Ärger über die E-Mail."))
        db.pageDao().upsert(PageEntity(id = 2, bookId = 1, name = "B", plain = "Nichts davon."))
    }

    @After fun tearDown() = db.close()

    private suspend fun hits(q: String) = repo.searchPageContent(1, q).map { it.id }

    @Test fun `umlauts match regardless of case and composition`() = runTest {
        for (q in listOf("ärger", "Ärger", "ÄRG", "a\u0308rger", "über")) assertEquals(q, listOf(1L), hits(q))
    }

    @Test fun `punctuation inside a word splits like the index does`() = runTest {
        for (q in listOf("E-Mail", "e-ma", "mail.", "\"E-Mail\"*")) assertEquals(q, listOf(1L), hits(q))
        assertEquals(emptyList<Long>(), hits("--"))
    }
}

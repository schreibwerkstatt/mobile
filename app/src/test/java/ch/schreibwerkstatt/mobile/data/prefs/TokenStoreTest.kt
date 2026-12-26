package ch.schreibwerkstatt.mobile.data.prefs

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Ablage des Device-Tokens: nie im Klartext, und ein anderes Token wird als solches erkannt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TokenStoreTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val token = "swd_geheim123"

    @Test fun `token survives a restart and is never stored in plain text`() {
        TokenStore(ctx, FakeTokenCipher()).save(token, "Pixel")

        val stored = ctx.getSharedPreferences("sw_token", Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse(stored.contains(token))
        val again = TokenStore(ctx, FakeTokenCipher())
        assertEquals(token, again.token())
        assertEquals("Pixel", again.deviceName())
        assertTrue(again.isPaired.value)
    }

    @Test fun `unreadable token means not paired instead of a crash`() {
        TokenStore(ctx, FakeTokenCipher()).save(token, null)
        val store = TokenStore(ctx, FakeTokenCipher(broken = true))
        assertNull(store.token())
        assertFalse(store.isPaired.value)
    }

    @Test fun `broken keystore keeps the token in memory only`() {
        val store = TokenStore(ctx, FakeTokenCipher(broken = true))
        store.save(token, null)
        assertEquals(token, store.token())
        assertNull(TokenStore(ctx, FakeTokenCipher()).token())
    }

    @Test fun `last token is still recognised after sign-out`() {
        val store = TokenStore(ctx, FakeTokenCipher())
        store.save(token, null)
        store.clear()
        assertNull(store.token())
        assertTrue(store.wasLastToken(token))
        assertFalse(store.wasLastToken("swd_anderes"))
    }

    @Test fun `token of an older version is taken over once and stays`() {
        val legacy = FakeLegacyTokens(LegacyTokens.Entry(token, "Pixel"))
        val store = TokenStore(ctx, FakeTokenCipher(), legacy)

        assertEquals(token, store.token())
        assertTrue(store.isPaired.value)
        assertNull(legacy.entry)
        val again = TokenStore(ctx, FakeTokenCipher(), legacy)
        assertEquals(token, again.token())
        assertEquals("Pixel", again.deviceName())
    }

    @Test fun `failed encryption keeps the old store for the next start`() {
        val legacy = FakeLegacyTokens(LegacyTokens.Entry(token, null))

        assertEquals(token, TokenStore(ctx, FakeTokenCipher(broken = true), legacy).token())
        assertEquals(token, legacy.entry?.token)

        assertEquals(token, TokenStore(ctx, FakeTokenCipher(), legacy).token())
        assertNull(legacy.entry)
    }

    @Test fun `failed write keeps the old store`() {
        val legacy = FakeLegacyTokens(LegacyTokens.Entry(token, null))

        assertEquals(token, TokenStore(FullDiskContext(ctx), FakeTokenCipher(), legacy).token())

        assertEquals(token, legacy.entry?.token)
    }

    @Test fun `sign-out also removes an old store that could not be taken over`() {
        val legacy = FakeLegacyTokens(LegacyTokens.Entry(token, null))
        val store = TokenStore(ctx, FakeTokenCipher(broken = true), legacy)
        assertEquals(token, store.token())

        store.clear()

        assertNull(legacy.entry)
        assertNull(TokenStore(ctx, FakeTokenCipher(), legacy).token())
    }

    private class FakeLegacyTokens(var entry: LegacyTokens.Entry?) : LegacyTokens {
        override fun read(context: Context) = entry
        override fun delete(context: Context) { entry = null }
    }

    /** SharedPreferences, deren `commit()` scheitert, wie bei vollem Speicher. */
    private class FullDiskContext(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val real = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by real {
                override fun edit(): SharedPreferences.Editor {
                    val editor = real.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun commit() = false
                    }
                }
            }
        }
    }
}

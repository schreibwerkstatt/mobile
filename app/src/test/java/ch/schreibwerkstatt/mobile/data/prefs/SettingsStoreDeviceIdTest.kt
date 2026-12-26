package ch.schreibwerkstatt.mobile.data.prefs

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SettingsStoreDeviceIdTest {
    @Test fun `concurrent first calls agree on one device id`() = runBlocking {
        val settings = SettingsStore(ApplicationProvider.getApplicationContext<Context>())
        val ids = List(20) { async(Dispatchers.IO) { settings.deviceId() } }.awaitAll()
        assertEquals(1, ids.toSet().size)
    }
}

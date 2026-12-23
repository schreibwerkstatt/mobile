package ch.schreibwerkstatt.mobile.audio

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SilenceDetectorTest {

    private val detector = SilenceDetector(speechAmplitude = 1_000, maxSegmentMs = 10_000, pollMs = 100)

    @Test fun `ends two seconds after speech`() = runTest {
        assertTrue(detector.awaitSegmentEnd({ true }, { if (currentTime <= 500) 5_000 else 0 }, {}))
        assertEquals(2_500, currentTime)
    }

    @Test fun `silence without speech runs until the limit`() = runTest {
        assertTrue(detector.awaitSegmentEnd({ true }, { 0 }, {}))
        assertEquals(10_000, currentTime)
    }

    @Test fun `a recording stopped elsewhere does not ask for a transcription`() = runTest {
        assertFalse(detector.awaitSegmentEnd({ currentTime < 300 }, { 5_000 }, {}))
    }
}

package ch.schreibwerkstatt.mobile.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Diktat-Ablauf, den Editor und Ideen-Erfassen teilen. */
@OptIn(ExperimentalCoroutinesApi::class)
class DictationSessionTest {

    private class FakeRecorder : DictationRecorder {
        override var isRecording = false
        var amplitude = 0
        var cancelled = 0
        var targets = mutableListOf<Pair<Long, Long?>>()
        val result = CompletableDeferred<Result<String>>()
        override fun currentAmplitude() = amplitude
        override fun startRecording(): Result<Unit> = Result.success(Unit).also { isRecording = true }
        override suspend fun stopAndTranscribe(bookId: Long, pageId: Long?): Result<String> {
            isRecording = false
            targets += bookId to pageId
            return result.await()
        }
        override fun cancel() { isRecording = false; cancelled++ }
    }

    private val rec = FakeRecorder()
    private val texts = mutableListOf<String>()
    private val errors = mutableListOf<Throwable>()

    private fun TestScope.session(target: DictationTarget? = DictationTarget(1, 2)) = DictationSession(
        recorder = rec, silence = SilenceDetector(1_000, 60_000L, 100L), scope = this,
        target = { target }, onText = { texts += it },
        onRecordFailed = { errors += it }, onTranscribeFailed = { errors += it },
    )

    @Test fun `second tap ends the recording and delivers the text`() = runTest {
        val s = session()
        s.toggle()
        assertTrue(s.state.value.recording)
        s.toggle(); runCurrent()
        assertTrue(s.state.value.transcribing)
        s.toggle() // während der Transkription wirkungslos
        assertFalse(rec.isRecording)
        rec.result.complete(Result.success("Hallo")); advanceUntilIdle()
        assertEquals(listOf("Hallo"), texts)
        assertEquals(listOf(1L to 2L), rec.targets)
        assertEquals(DictationState(), s.state.value)
    }

    @Test fun `a pause after speech ends the segment by itself`() = runTest {
        val s = session()
        rec.amplitude = 5_000
        s.toggle(); advanceTimeBy(1_000)
        assertTrue(s.state.value.level > 0f)
        rec.amplitude = 0
        advanceTimeBy(3_000)
        assertTrue(s.state.value.transcribing)
        rec.result.complete(Result.failure(IllegalStateException("x"))); advanceUntilIdle()
        assertEquals(1, errors.size)
        assertFalse(s.state.value.transcribing)
    }

    @Test fun `cancel and a missing target send nothing`() = runTest {
        val s = session(target = null)
        s.toggle(); s.toggle(); advanceUntilIdle()
        s.toggle(); s.cancel(); advanceUntilIdle()
        assertEquals(2, rec.cancelled)
        assertTrue(rec.targets.isEmpty())
        assertEquals(DictationState(), s.state.value)
    }
}

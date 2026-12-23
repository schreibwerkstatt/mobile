package ch.schreibwerkstatt.mobile.audio

import ch.schreibwerkstatt.mobile.ui.components.UiError
import ch.schreibwerkstatt.mobile.ui.components.toUiError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Schutz vor dem 5-MB-Segment-Limit des STT-Proxys (siehe Mutterprojekt
 * routes/stt.js). Reiner JVM-Test der Grössen-Guard- und Fehler-Mapping-Logik
 * aus [DictationController] — ohne MediaRecorder/Netzwerk.
 */
class DictationSizeLimitTest {

    @Test fun `limit is exactly five mebibytes`() {
        assertEquals(5 * 1024 * 1024, DictationController.MAX_SEGMENT_BYTES)
    }

    @Test fun `segment at the limit is allowed`() {
        assertFalse(DictationController.segmentTooLarge(DictationController.MAX_SEGMENT_BYTES))
    }

    @Test fun `one byte over the limit is rejected`() {
        assertTrue(DictationController.segmentTooLarge(DictationController.MAX_SEGMENT_BYTES + 1))
    }

    @Test fun `small and empty segments are allowed`() {
        assertFalse(DictationController.segmentTooLarge(0))
        assertFalse(DictationController.segmentTooLarge(64_000)) // ~1 s bei 64 kbit/s
    }

    @Test fun `oversized segment is recognised by code and by status`() {
        assertEquals(SttError.AUDIO_TOO_LARGE, DictationController.sttError(413, "stt_audio_too_large"))
        assertEquals(SttError.AUDIO_TOO_LARGE, DictationController.sttError(413, null))
    }

    @Test fun `other error codes keep their own cause`() {
        assertEquals(SttError.DISABLED, DictationController.sttError(404, "stt_disabled"))
        assertEquals(SttError.UNSUPPORTED_AUDIO, DictationController.sttError(415, "stt_unsupported_audio"))
        assertEquals(SttError.UPSTREAM, DictationController.sttError(502, "stt_upstream"))
    }

    @Test fun `unknown error falls back to the http status`() {
        assertEquals(null, DictationController.sttError(500, null))
        assertEquals(UiError.Server(500), SttException(500, null).toUiError())
        assertEquals(UiError.Dictation(SttError.TIMEOUT), SttException(408, SttError.TIMEOUT).toUiError())
    }
}

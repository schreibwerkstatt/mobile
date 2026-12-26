package ch.schreibwerkstatt.mobile.data.repo

import org.junit.Assert.assertEquals
import org.junit.Test

/** Grosse Fotos werden schon beim Dekodieren verkleinert, sonst reicht der Speicher nicht. */
class ImageSampleSizeTest {
    @Test fun `long edge stays between 2250 and 4500 px once it is reduced`() {
        assertEquals(1, ResearchRepository.imageSampleSize(3000))
        assertEquals(1, ResearchRepository.imageSampleSize(4500))
        assertEquals(2, ResearchRepository.imageSampleSize(8160))
        assertEquals(4, ResearchRepository.imageSampleSize(16320))
    }
}

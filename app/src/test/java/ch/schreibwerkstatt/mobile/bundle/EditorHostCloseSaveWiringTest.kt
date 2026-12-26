package ch.schreibwerkstatt.mobile.bundle

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verdrahtungs-Guard für den Schliess-Save: host.html muss `saveSettled` erst NACH dem
 * abgeschlossenen letzten Save melden, und auch dann, wenn er scheitert. Bundles mit
 * `onSaveFailed` baut sie dafür mit `destroy()` ab — nur das meldet den gescheiterten Text.
 */
class EditorHostCloseSaveWiringTest {

    @Test fun `host reports settled after awaiting the save`() {
        val file = listOf("src/main/assets/editor-host/host.html", "app/src/main/assets/editor-host/host.html")
            .map(::File).first { it.exists() }
        val body = file.readText().substringAfter("async saveAndSettle(token) {").substringBefore("\n        },")
        for (call in listOf("await h.destroy()", "await h?.save()")) {
            val save = body.indexOf(call)
            assertTrue("$call muss abgewartet werden", save >= 0)
            assertTrue("Fehler dürfen die Meldung nicht verhindern", body.substring(0, save).contains("try {"))
            assertTrue(body.indexOf("SWHost.saveSettled(") > save)
        }
    }
}

package ch.schreibwerkstatt.mobile.bundle

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verdrahtungs-Guard für den Schliess-Save: host.html muss `saveSettled` erst NACH dem
 * abgeschlossenen `handle.save()` melden, und auch dann, wenn der Save scheitert.
 */
class EditorHostCloseSaveWiringTest {

    @Test fun `host reports settled after awaiting the save`() {
        val file = listOf("src/main/assets/editor-host/host.html", "app/src/main/assets/editor-host/host.html")
            .map(::File).first { it.exists() }
        val body = file.readText().substringAfter("async saveAndSettle(token) {").substringBefore("\n        },")
        val save = body.indexOf("await window.__swHandle?.save()")
        assertTrue("handle.save() muss abgewartet werden", save >= 0)
        assertTrue("Fehler dürfen die Meldung nicht verhindern", body.substring(0, save).contains("try {"))
        assertTrue(body.indexOf("SWHost.saveSettled(") > save)
    }
}

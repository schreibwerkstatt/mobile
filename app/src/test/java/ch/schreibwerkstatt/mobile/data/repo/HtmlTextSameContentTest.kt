package ch.schreibwerkstatt.mobile.data.repo

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Was als Merge zählt: sichtbare Unterschiede ja, reine Server-Normalisierung nein. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class HtmlTextSameContentTest {

    private fun same(a: String, b: String) = assertTrue("$a ≙ $b", HtmlText.sameContent(a, b))
    private fun differs(a: String, b: String) = assertFalse("$a ≠ $b", HtmlText.sameContent(a, b))

    @Test fun `normalisation is not a change`() {
        same("<p>local</p>", "<p data-bid=\"a1\">local</p>")
        same("<p>a</p><p>b</p>", "<p>a</p>\n<p>b</p>\n")
        same("<p><b>x</b> <i>y</i></p>", "<p><strong>x</strong> <em>y</em></p>")
        same("<p><span class=\"f\">x</span></p>", "<p>x</p>")
        same("<p>a</p><p><br></p>", "<p>a</p>")
        same("<p>x<br></p>", "<p>x</p>")
        same("<p>K&uuml;che &amp; Bad&nbsp;1</p>", "<p>Küche &amp; Bad 1</p>")
        same("<hr>", "<hr/>")
        same("<input type=\"checkbox\" checked>", "<input checked=\"\" type=\"checkbox\">")
    }

    @Test fun `text formatting links and checkboxes are changes`() {
        differs("<p>a</p>", "<p>b</p>")
        differs("<p>ein Wort</p>", "<p>ein <em>Wort</em></p>")
        differs("<p>Titel</p>", "<h2>Titel</h2>")
        differs("<p>a b</p>", "<p>a</p><p>b</p>")
        differs("<p>a &amp; b</p>", "<p>ab</p>")
        differs("<a href=\"https://a\">x</a>", "<a href=\"https://b\">x</a>")
        differs("<input type=\"checkbox\">", "<input type=\"checkbox\" checked>")
        differs("<hr>", "<hr class=\"pagebreak\">")
    }
}

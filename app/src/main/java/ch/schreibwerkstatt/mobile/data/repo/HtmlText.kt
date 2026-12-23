package ch.schreibwerkstatt.mobile.data.repo

import androidx.core.text.HtmlCompat

/**
 * Wandelt den serverseitigen Seiten-HTML in durchsuchbaren Klartext um — für den
 * FTS-Index ([ch.schreibwerkstatt.mobile.data.db.PageEntity.plain]) und damit auch
 * für saubere Treffer-Snippets ohne Markup. CPU-only, ohne Context.
 */
object HtmlText {
    private val WHITESPACE = Regex("\\s+")

    fun toPlain(html: String?): String? {
        if (html == null) return null
        if (html.isBlank()) return ""
        val text = HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT).toString()
        return text.replace(WHITESPACE, " ").trim()
    }

    /**
     * Zeigen beide Fassungen dasselbe — Text UND Auszeichnung? Unterschiede, die nur aus
     * der Normalisierung stammen (Block-Kennungen, Klassen, `<span>`, `b`/`strong`, leere
     * Absätze, Leerraum, Entities), zählen nicht. Der reine Textvergleich reicht nicht:
     * Setzt jemand anders ein Wort kursiv oder hakt eine Checkbox ab, bliebe das unbemerkt.
     */
    fun sameContent(a: String?, b: String?): Boolean = a == b || signature(a) == signature(b)

    private fun signature(html: String?): String {
        val out = StringBuilder()
        var pos = 0
        val src = html.orEmpty().replace(COMMENT, "")
        for (m in TAG.findAll(src)) {
            out.append(decode(src.substring(pos, m.range.first)))
            pos = m.range.last + 1
            val closing = m.groupValues[1].isNotEmpty()
            val raw = m.groupValues[2].lowercase()
            if (raw == "span") continue
            val name = TAG_ALIASES[raw] ?: raw
            out.append(if (closing) "\u0001/" else "\u0001").append(name)
            if (!closing) appendAttributes(out, name, m.groupValues[3])
            out.append('\u0002')
        }
        out.append(decode(src.substring(pos)))
        return out.toString()
            .replace(SPACES, " ")
            .replace(SPACE_AROUND_BLOCK, "$1")
            .replace(TRAILING_BR, "$1")
            .replace(EMPTY_PARAGRAPH, "")
            .trim()
    }

    /** Nur Attribute, die der Leser sieht bzw. die den Inhalt tragen. */
    private fun appendAttributes(out: StringBuilder, tag: String, attributes: String) {
        val wanted = when (tag) {
            "a" -> "href"
            "img" -> "src"
            "hr" -> "class" // pagebreak / blankpage
            "input" -> "checked"
            else -> return
        }
        val hit = ATTRIBUTE.findAll(attributes).firstOrNull { it.groupValues[1].equals(wanted, ignoreCase = true) } ?: return
        out.append(' ').append(wanted)
        if (wanted != "checked") {
            val value = hit.groupValues.drop(2).firstOrNull { it.isNotEmpty() }.orEmpty()
            out.append('=').append(decode(value).trim())
        }
    }

    private fun decode(text: String): String =
        if ('&' !in text) text
        // Leerraum am Rand schluckt fromHtml — er trennt hier aber Wörter von Tags.
        else text.takeWhile(Char::isWhitespace) +
            HtmlCompat.fromHtml(text, HtmlCompat.FROM_HTML_MODE_COMPACT) +
            text.takeLastWhile(Char::isWhitespace)

    private val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    private val TAG = Regex("""<(/?)([a-zA-Z][a-zA-Z0-9]*)((?:[^>"']|"[^"]*"|'[^']*')*)>""")
    private val ATTRIBUTE = Regex("""([a-zA-Z-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'/>]+)))?""")
    private val TAG_ALIASES = mapOf("b" to "strong", "i" to "em", "strike" to "s", "del" to "s")
    private const val BLOCK = "\u0001/?(?:p|div|h[1-6]|ul|ol|li|blockquote|pre|hr|br|table|thead|tbody|tr|td|th|figure|figcaption|input)(?: [^\u0002]*)?\u0002"
    private val SPACES = Regex("[\\s\\u00A0\\u200B\\uFEFF]+")
    private val SPACE_AROUND_BLOCK = Regex(" ?($BLOCK) ?")
    /** `<br>` als Platzhalter am Blockende. */
    private val TRAILING_BR = Regex("(?:\u0001br\u0002)+(\u0001/(?:p|div|h[1-6]|li|blockquote|td|th)\u0002)")
    private val EMPTY_PARAGRAPH = Regex("\u0001p\u0002\u0001/p\u0002")
}

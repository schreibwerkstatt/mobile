package ch.schreibwerkstatt.mobile.data.repo

import ch.schreibwerkstatt.mobile.data.net.dto.ChapterNodeDto
import ch.schreibwerkstatt.mobile.data.net.dto.TreeDto
import ch.schreibwerkstatt.mobile.data.net.dto.TreePageDto

/** Alle Kapitelknoten flach (verschachtelte `subchapters` mit eingeschlossen). */
internal fun collectChapters(tree: TreeDto): List<ChapterNodeDto> {
    val out = mutableListOf<ChapterNodeDto>()
    fun rec(c: ChapterNodeDto) { out += c; c.subchapters.forEach(::rec) }
    tree.chapters.forEach(::rec)
    return out
}

/** Alle Seiten des Baums (Top-Level + in Kapiteln). */
internal fun collectPages(tree: TreeDto): List<TreePageDto> =
    tree.topPages + collectChapters(tree).flatMap { it.pages }

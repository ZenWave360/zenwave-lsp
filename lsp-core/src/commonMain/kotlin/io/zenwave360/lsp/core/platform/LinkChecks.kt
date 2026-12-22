package io.zenwave360.lsp.core.platform

import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.Range
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The checks of the links of the open documents: which one is the latest of each, for how long a document has gone without the result
 * of one, and what the last result was. A check is superseded by a later one, by an edit and by closing its document.
 */
internal class LinkChecks(private val timeSource: TimeSource) {
    private val lock = PlatformReadWriteLock()
    private val documents = mutableMapOf<String, Document>()

    /** Never goes back, so a check from before a document was closed is not taken for one of the document opened again. */
    private var lastCheck = 0

    private class Document(lastCheck: Int) {
        var latest = 0

        /** The last check published; at first the last one numbered before the document was opened, so none of those is. */
        var published = lastCheck

        /** When the first check since the last result was asked for; null when none was. */
        var pendingSince: TimeMark? = null
        var shown: LinkFindings? = null
    }

    fun begin(uri: String): Int = lock.write {
        val document = documents.getOrPut(FileUris.key(uri)) { Document(lastCheck) }
        if (document.pendingSince == null) document.pendingSince = timeSource.markNow()
        (++lastCheck).also { document.latest = it }
    }

    fun isLatest(uri: String, check: Int): Boolean = lock.read { documents[FileUris.key(uri)]?.latest == check }

    /** For how long the document has been waiting for the result of a check, over all those superseded meanwhile. */
    private fun pendingFor(uri: String): Duration = lock.read { documents[FileUris.key(uri)]?.pendingSince?.elapsedNow() ?: Duration.ZERO }

    /** The [pause] before a check of the document, or what is left of [ENOUGH] when that is less. */
    fun shortened(pause: Duration, uri: String): Duration = minOf(pause, (ENOUGH - pendingFor(uri)).coerceAtLeast(Duration.ZERO))

    /** The document says [text] now: the check under way is not of it, and what was found moves with its lines. */
    fun edited(uri: String, text: String) = lock.write {
        val document = documents[FileUris.key(uri)] ?: return@write
        document.latest = ++lastCheck
        document.shown = document.shown?.on(text)
    }

    fun closed(uri: String) {
        lock.write { documents.remove(FileUris.key(uri)) }
    }

    /** What the last check found, on the lines that did not change since. */
    fun shown(uri: String): List<Diagnostic> = lock.read { documents[FileUris.key(uri)]?.shown?.diagnostics.orEmpty() }

    /**
     * Gives [publish] the result of [check], [found] in [checked]. When the document was edited, or checked again, while it was worked
     * out, that is only done when it has been without a result for [ENOUGH], and with what still holds for the text it has [now]:
     * otherwise someone who types faster than a check runs would never see one. Nothing supersedes or closes the document meanwhile.
     */
    fun publish(uri: String, check: Int, checked: String, found: List<Diagnostic>, now: () -> String?, publish: (List<Diagnostic>) -> Unit) = lock.write {
        val document = documents[FileUris.key(uri)] ?: return@write
        val text = now() ?: return@write
        val latest = document.latest == check
        if (!latest && (check <= document.published || pendingFor(uri) < ENOUGH)) return@write
        document.published = check
        document.pendingSince = if (latest) null else timeSource.markNow()
        val shown = LinkFindings(checked, found).on(text)
        document.shown = shown
        publish(shown.diagnostics)
    }

    companion object {
        /** How long a document goes without the result of a check because of what comes meanwhile. */
        val ENOUGH = 2.seconds
    }
}

/** What a check found in a [text]. */
internal class LinkFindings(private val text: String, val diagnostics: List<Diagnostic>) {

    /**
     * What still holds a place in [newText]: the lines before the first one that changed stay, those after the last one move, and a
     * finding on those between is dropped, as is one whose words name a line when the lines moved.
     */
    fun on(newText: String): LinkFindings {
        if (newText == text) return this
        val old = text.split('\n')
        val new = newText.split('\n')
        val most = minOf(old.size, new.size)
        var before = 0
        while (before < most && old[before] == new[before]) before++
        var after = 0
        while (after < most - before && old[old.size - 1 - after] == new[new.size - 1 - after]) after++
        val moved = new.size - old.size

        fun move(range: Range): Range? = when {
            range.end.line < before -> range
            range.start.line >= old.size - after -> Range(range.start.down(moved), range.end.down(moved))
            else -> null
        }
        fun saysALine(words: String) = moved != 0 && NAMED_LINE.containsMatchIn(words)

        return LinkFindings(newText, diagnostics.mapNotNull { diagnostic ->
            val range = move(diagnostic.range) ?: return@mapNotNull null
            if (saysALine(diagnostic.message) || diagnostic.data.values.any(::saysALine)) return@mapNotNull null
            diagnostic.copy(range = range, relatedInformation = diagnostic.relatedInformation.mapNotNull { related ->
                when {
                    related.uri != diagnostic.uri -> related
                    saysALine(related.message) -> null
                    else -> move(related.range)?.let { related.copy(range = it) }
                }
            })
        })
    }

    private fun Position.down(lines: Int) = Position(line + lines, character)

    private companion object {
        /** `line 12`, the `12: ` a step of a trace begins with, and the `|12` some subjects of the explorer end with. */
        val NAMED_LINE = Regex("""\bline \d|^\d+: |\|\d+\b""")
    }
}

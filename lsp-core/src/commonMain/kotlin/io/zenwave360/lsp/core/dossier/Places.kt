package io.zenwave360.lsp.core.dossier

import io.zenwave360.lsp.core.index.WorkspaceDirectories
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.LoaderDocumentReader

/** Where a URI is: its scheme and host, and the decoded segments of its path. */
internal data class Place(val root: String, val segments: List<String>) {
    val parent: Place get() = copy(segments = segments.dropLast(1))

    fun child(name: String) = copy(segments = segments + name)

    fun isInside(other: Place) = root == other.root && segments.size > other.segments.size && shared(other) == other.segments.size

    /** The path from the folder [from] to this place, which has the same root. */
    fun path(from: Place): List<String> = shared(from).let { shared -> List(from.segments.size - shared) { ".." } + segments.drop(shared) }

    /** How many folders both have from the root. */
    private fun shared(other: Place): Int = segments.zip(other.segments).takeWhile { (a, b) -> a == b }.size

    companion object {
        fun of(uri: String): Place {
            val address = FileUris.key(uri).substringBefore('#').substringBefore('?')
            val path = address.substringAfter("://")
            val host = path.substringBefore('/')
            return Place(address.substringBefore("://") + "://" + host, path.drop(host.length).split('/').filter { it.isNotEmpty() }.map(FileUris::decode))
        }
    }
}

/**
 * One spelling for a file where the file system does not tell `A` from `a`: the one on disk, or the first one seen when the disk gives
 * another path, as below a link. A file that is not there, and one of a system that does tell them apart, stays as it is written.
 */
internal class FileSpellings(private val directories: WorkspaceDirectories) {
    private val known = mutableMapOf<String, String>()
    private val first = mutableMapOf<Pair<String, String>, String>()

    suspend fun of(uri: String): String {
        if (!uri.startsWith("file:", ignoreCase = true)) return uri
        val key = FileUris.key(uri)
        if ('#' in key) return key
        return known.getOrPut(key) {
            val path = LoaderDocumentReader.loaderLocation(key)
            val real = directories.realPath(path)?.replace('\\', '/') ?: return key
            if (real == path) return@getOrPut key
            first.getOrPut(key.lowercase() to real) {
                if (!real.equals(path, ignoreCase = true)) return@getOrPut key
                val place = Place.of(key)
                FileUris.key(place.root + "/" + real.split('/').takeLast(place.segments.size).joinToString("/", transform = FileUris::encodeSegment))
            }
        }
    }

    /** [uri], which may not exist, with the spelling of its folder. */
    suspend fun inFolder(uri: String): String {
        val place = Place.of(uri)
        if (!uri.startsWith("file:", ignoreCase = true) || place.segments.size < 2) return uri
        return of(place.root + "/" + place.parent.segments.joinToString("/", transform = FileUris::encodeSegment)) + "/" + FileUris.encodeSegment(place.segments.last())
    }
}

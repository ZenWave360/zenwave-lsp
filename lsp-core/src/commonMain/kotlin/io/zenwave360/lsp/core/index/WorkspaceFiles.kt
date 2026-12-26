package io.zenwave360.lsp.core.index

import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.LoaderDocumentReader

/** One entry of a directory. A link to a directory, a Windows junction too, is not reported as a directory, so it is not followed. */
class DirectoryEntry(val name: String, val isDirectory: Boolean)

/** The platform's way to list a local directory; the one thing the file-set scan needs from the file system. */
fun interface WorkspaceDirectories {
    /** The entries of the directory at [path], or null when it cannot be read or this platform has no file system. */
    suspend fun entries(path: String): List<DirectoryEntry>?

    /** The path that the file system gives to the file or directory at [path], without links and as it is written there; null when it is not there. */
    suspend fun realPath(path: String): String? = null
}

/** The local directories of this platform: the JVM file system, Node's `fs`, nothing in a browser. */
expect fun platformWorkspaceDirectories(): WorkspaceDirectories

/** The text of the local file at [path], which is used as it is: a `#` in it is part of a name. */
internal expect suspend fun readLocalFile(path: String): String

/** Gives the event loop (JS) or the other threads (JVM) a turn. Resumes at once when nothing is waiting. */
expect suspend fun yieldToEventLoop()

/**
 * Which local files the background index looks at (NAV-Q11): files of a supported language under a workspace folder,
 * skipping dot-directories (`.git`, `.claude`, `.zenwave`, ...) and `node_modules`, `target` and `build`.
 * The manifest is not the source of the set.
 */
object WorkspaceFileRules {
    private val skippedDirectories = setOf("node_modules", "target", "build")

    fun skipsDirectory(name: String): Boolean = name.startsWith(".") || name in skippedDirectories

    fun hasSupportedExtension(name: String, extensions: Set<String>): Boolean =
        extensions.any { name.endsWith(it, ignoreCase = true) }

    /** The path of [uri] below [folderUri] when it is a `file:` URI inside it, else null. Both are compared as [FileUris.key] writes them. */
    fun relativePath(folderUri: String, uri: String): String? {
        val prefix = FileUris.key(folderUri).trimEnd('/') + "/"
        val key = FileUris.key(uri)
        if (!key.startsWith("file:") || !key.startsWith(prefix) || key.length == prefix.length) return null
        return key.substring(prefix.length)
    }

    /** True when [uri] is a supported file under [folderUri] that no skipped directory contains. */
    fun accepts(folderUri: String, uri: String, extensions: Set<String>): Boolean {
        val relative = relativePath(folderUri, uri) ?: return false
        val segments = relative.substringBefore('#').substringBefore('?').split('/')
        return segments.dropLast(1).none(::skipsDirectory) && hasSupportedExtension(segments.last(), extensions)
    }

    fun encodeSegment(name: String): String = FileUris.encodeSegment(name)
}

/** Lists the supported files under a workspace folder, giving way through [tick] between directories. It lists up to [maxDirectories]. */
internal class WorkspaceScanner(
    private val directories: WorkspaceDirectories,
    extensions: Set<String>,
    /** Whether to leave out a directory, by its name and its URI. */
    private val skips: (name: String, uri: String) -> Boolean = { name, _ -> WorkspaceFileRules.skipsDirectory(name) },
    private val maxDirectories: Int = Int.MAX_VALUE,
    /** Whether a file is one of those to find, by its name. */
    private val accepts: (name: String) -> Boolean = { WorkspaceFileRules.hasSupportedExtension(it, extensions) },
) {
    /** The last scan left directories without listing. */
    var stopped = false
        private set

    /** The last scan could not list the folder it was given: it has nothing to say about what is there. */
    var unlisted = false
        private set

    suspend fun scan(folderUri: String, tick: suspend () -> Unit): List<String> {
        val root = LoaderDocumentReader.loaderLocation(folderUri).trimEnd('/', '\\')
        val found = mutableListOf<String>()
        val pending = ArrayDeque<Pair<String, String>>()
        pending.add(root to folderUri.trimEnd('/'))
        var listed = 0
        stopped = false
        unlisted = false
        while (pending.isNotEmpty()) {
            if (listed++ == maxDirectories) {
                stopped = true
                break
            }
            val (path, uri) = pending.removeFirst()
            tick()
            val entries = directories.entries(path)?.sortedBy { it.name }
            if (entries == null) {
                if (path == root) unlisted = true
                continue
            }
            for (entry in entries) {
                tick()
                val childPath = "$path/${entry.name}"
                val childUri = "$uri/${WorkspaceFileRules.encodeSegment(entry.name)}"
                if (entry.isDirectory) {
                    if (!skips(entry.name, childUri)) pending.add(childPath to childUri)
                } else if (accepts(entry.name)) {
                    found += childUri
                }
            }
        }
        return found
    }
}

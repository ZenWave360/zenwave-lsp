package io.zenwave360.lsp.core.index

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

actual fun platformWorkspaceDirectories(): WorkspaceDirectories = object : WorkspaceDirectories {
    override suspend fun entries(path: String) = try {
        Path.of(path).takeIf { Files.isDirectory(it) }?.let(::list)
    } catch (e: Exception) {
        null
    }

    override suspend fun realPath(path: String) = try {
        Path.of(path).toRealPath().toString()
    } catch (e: Exception) {
        null
    }
}

/** A Windows junction is a directory for Java, and not a symbolic link: only its real path says that it leads elsewhere. */
private fun isPlainDirectory(path: Path, attributes: BasicFileAttributes): Boolean = try {
    attributes.isDirectory && (!attributes.isOther || path.toRealPath() == path.parent.toRealPath().resolve(path.fileName))
} catch (e: IOException) {
    false
}

/** Java gives the attributes of each entry with the listing only to a walk; asking for them one by one is slow on Windows. */
private fun list(directory: Path): List<DirectoryEntry> {
    val entries = mutableListOf<DirectoryEntry>()
    Files.walkFileTree(directory, emptySet(), 1, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            entries += DirectoryEntry(file.fileName.toString(), isPlainDirectory(file, attrs))
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
            if (file == directory) throw exc
            entries += DirectoryEntry(file.fileName.toString(), false)
            return FileVisitResult.CONTINUE
        }
    })
    return entries
}

internal actual suspend fun readLocalFile(path: String): String = Files.readAllBytes(Path.of(path)).decodeToString()

actual suspend fun yieldToEventLoop() = kotlinx.coroutines.yield()

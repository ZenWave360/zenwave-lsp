package io.zenwave360.lsp.core.index

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

actual fun platformWorkspaceDirectories(): WorkspaceDirectories = object : WorkspaceDirectories {
    override suspend fun entries(path: String) = try {
        File(path).listFiles()?.map { DirectoryEntry(it.name, isPlainDirectory(it.toPath())) }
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
private fun isPlainDirectory(path: Path): Boolean = try {
    val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    attributes.isDirectory && (!attributes.isOther || path.toRealPath() == path.parent.toRealPath().resolve(path.fileName))
} catch (e: Exception) {
    false
}

internal actual suspend fun readLocalFile(path: String): String = Files.readAllBytes(Path.of(path)).decodeToString()

actual suspend fun yieldToEventLoop() = kotlinx.coroutines.yield()

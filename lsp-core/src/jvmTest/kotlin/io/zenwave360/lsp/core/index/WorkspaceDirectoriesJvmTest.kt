package io.zenwave360.lsp.core.index

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue

/** The folders a scan lists on the JVM (NAV-Q11, spec:flows/dossier#dos-r23). */
class WorkspaceDirectoriesJvmTest {
    private lateinit var root: Path
    private val links = mutableListOf<Path>()
    private val directories = platformWorkspaceDirectories()

    @BeforeTest
    fun aProject() {
        root = Files.createTempDirectory("links")
        Files.createDirectories(root.resolve("project/flows"))
        Files.writeString(root.resolve("project/flows/buy.zfl"), "")
        Files.writeString(root.resolve("project/GLOSSARY.md"), "")
    }

    @AfterTest
    fun delete() {
        links.forEach(Files::delete)
        root.toFile().deleteRecursively()
    }

    private suspend fun check(link: (Path, Path) -> Unit) {
        fun linked(name: String) = root.resolve(name).also { link(it, root.resolve("project")); links.add(it) }
        val workspace = linked("workspace")
        linked("project/loop")

        assertEquals(
            listOf("GLOSSARY.md" to false, "flows" to true, "loop" to false),
            directories.entries(workspace.toString())!!.map { it.name to it.isDirectory }.sortedBy { it.first },
        )
        val uri = workspace.toUri().toString().trimEnd('/')
        assertEquals(listOf("$uri/GLOSSARY.md", "$uri/flows/buy.zfl"), WorkspaceScanner(directories, setOf(".zfl", ".md")).scan(uri) {})
    }

    @Test
    fun aWorkspaceFolderThatIsASymbolicLinkIsListedAndTheLinksInItAreNotFollowed() = runTest {
        check { link, target ->
            val created = try { Files.createSymbolicLink(link, target); true } catch (e: IOException) { false }
            assumeTrue("symbolic links cannot be created here", created)
        }
    }

    @Test
    fun aWorkspaceFolderThatIsAJunctionIsListedAndTheJunctionsInItAreNotFollowed() = runTest {
        assumeTrue(File.separatorChar == '\\')
        check { link, target ->
            val process = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start()
            val output = process.inputStream.readBytes().decodeToString()
            assertEquals(0, process.waitFor(), output)
        }
    }

    @Test
    fun aFileAndWhatIsNotThereHaveNoEntries() = runTest {
        assertNull(directories.entries(root.resolve("project/GLOSSARY.md").toString()))
        assertNull(directories.entries(root.resolve("none").toString()))
    }
}

package app.pocketdsh

import java.io.File
import java.io.OutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Direct access with MANAGE_EXTERNAL_STORAGE, rooted strictly inside the default home. */
internal class LocalHomeStorage(directory: File) : WorkspaceStorage {
    private val root = directory.canonicalFile

    private fun resolve(path: String): File {
        val file = if (path == ".") root else workspacePath(path).fold(root) { dir, part -> File(dir, part) }
        require(file.absoluteFile == file.canonicalFile) { "Links outside the global directory are not supported." }
        return file
    }

    private fun file(path: String) = resolve(path).also { require(it != root) }
    override fun location() = root.absolutePath
    override fun runtimeDirectory() = location().takeIf { root.isDirectory && root.canRead() }
    override fun canWriteWorkspace() = root.canWrite()
    override fun exists(path: String) = file(path).exists()
    internal fun isFolder(path: String) = file(path).isDirectory
    override fun byteSize(path: String) = file(path).length()
    override fun modifiedAt(path: String) = file(path).lastModified()
    fun deliverable(path: String) = file(path).also { require(it.isFile) { "Not a regular file." } }
    override fun open(path: String) = file(path).inputStream()
    override fun write(path: String, writer: (OutputStream) -> Unit) {
        val target = file(path)
        val temp = File.createTempFile(".incoming-", ".tmp", target.parentFile)
        try {
            temp.outputStream().use(writer)
            Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }
    override fun deleteFolder(path: String, recursive: Boolean) {
        val target = file(path)
        require(target.isDirectory) { "The folder does not exist." }
        if (!recursive) {
            check(target.delete()) { "Folder is not empty or cannot be deleted." }
            return
        }
        // No FOLLOW_LINKS: a link inside the folder is deleted without visiting its target.
        Files.walkFileTree(target.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    override fun deleteFile(path: String) {
        val target = file(path)
        check(target.isFile && target.delete()) { "Could not delete file." }
    }
    override fun listFolder(path: String): List<String> {
        val dir = resolve(path)
        return checkNotNull(dir.listFiles()).asSequence().filter { validPathPart(it.name) && it.canonicalFile == it }
            .map { it.name + if (it.isDirectory) "/" else "" }.sorted().take(5001).toList()
    }
    override fun listForRemoval(path: String): List<String> {
        val dir = file(path)
        require(dir.isDirectory)
        return checkNotNull(dir.listFiles()).map { child ->
            require(child.canonicalFile == child && !Files.isSymbolicLink(child.toPath()) &&
                validPathPart(child.name) && (child.isDirectory || child.isFile)) {
                "Cannot back up a link or unsupported folder entry."
            }
            child.name + if (child.isDirectory) "/" else ""
        }
    }
    override fun createFolder(path: String): String {
        check(file(path).mkdir()) { "Could not create folder." }
        return path
    }
    private fun relocate(path: String, destination: String): String {
        val source = file(path)
        val target = file(destination)
        check(source.isDirectory && !target.exists() && source.renameTo(target)) { "Could not move folder." }
        return destination
    }
    override fun renameFolder(path: String, name: String): String {
        require(validPathPart(name))
        return relocate(path, (workspacePath(path).dropLast(1) + name).joinToString("/"))
    }
    override fun moveFolder(path: String, destination: String): String =
        relocate(path, (if (destination == ".") "" else "$destination/") + workspacePath(path).last())

    override fun list(): List<String> = resolve(".").walkTopDown()
        .onEnter { it.canonicalFile == it }.filter { it.isFile && it.canonicalFile == it }
        .map { it.relativeTo(root).invariantSeparatorsPath }.take(200).toList()
}

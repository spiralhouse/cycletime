package io.spiralhouse.cycletime.cli.bridge

import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.text.Normalizer

/**
 * The folder an agent is working on: the git root if there is one, else the folder itself.
 * Every worktree of a repository counts as that repository.
 */
fun findWorkspace(
    env: Map<String, String> = System.getenv(),
    workingDirectory: Path = Paths.get("")
): Path {
    // Under a locale that is not UTF-8, Java cannot even form a path with other letters in it.
    val named = env["CLAUDE_PROJECT_DIR"]?.takeIf { it.isNotBlank() }
        ?.let { runCatching { Paths.get(it) }.getOrNull() }
    val start = (named?.takeIf(Files::isDirectory) ?: workingDirectory).toAbsolutePath()
    val real = runCatching { start.toRealPath() }.getOrDefault(start.normalize())
    // A worktree has a .git file, a repository a .git folder.
    val root = generateSequence(real) { it.parent }.firstOrNull { Files.exists(it.resolve(".git")) } ?: return real
    return mainRepository(root) ?: root
}

/**
 * For a linked worktree, the repository it belongs to, found through the common git directory.
 * Null for anything else, including submodules, which are projects of their own.
 */
private fun mainRepository(root: Path): Path? = runCatching {
    val pointer = root.resolve(".git")
    if (!Files.isRegularFile(pointer, LinkOption.NOFOLLOW_LINKS)) return null
    val gitDirectory = root.resolve(Files.readString(pointer).trim().removePrefix("gitdir:").trim()).toRealPath()
    // Only a worktree's git directory names a common one.
    val commonFile = gitDirectory.resolve("commondir")
    if (!Files.isRegularFile(commonFile)) return null
    val common = gitDirectory.resolve(Files.readString(commonFile).trim()).toRealPath()
    // Anyone can put a .git file in a folder they hand over. Only git writes these two things:
    // the worktree's directory inside the repository, and there the way back to this folder.
    if (gitDirectory.parent != common.resolve("worktrees")) return null
    val back = gitDirectory.resolve(Files.readString(gitDirectory.resolve("gitdir")).trim())
    if (back.fileName.toString() != ".git" || !Files.isSameFile(back.parent, root)) return null
    // A bare repository has no checkout of its own; its directory then stands for all of them.
    if (common.fileName.toString() == ".git") common.parent else common
}.getOrNull()

/** Percent-encoded UTF-8, so that any path fits in a header. */
fun encodeHeader(path: Path): String = encodeHeader(path.toString(), onMac = "Mac" in System.getProperty("os.name"))

/** A Mac takes é as one character or as e and an accent for the same folder; elsewhere those are two folders. */
internal fun encodeHeader(path: String, onMac: Boolean): String {
    val name = if (onMac) Normalizer.normalize(path, Normalizer.Form.NFC) else path
    return URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20")
}

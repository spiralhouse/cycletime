package io.spiralhouse.cycletime.cli.bridge

import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** The folder an agent is working on: the git root if there is one, else the folder itself. */
fun findWorkspace(
    env: Map<String, String> = System.getenv(),
    workingDirectory: Path = Paths.get("")
): Path {
    val named = env["CLAUDE_PROJECT_DIR"]?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
    val start = (named?.takeIf(Files::isDirectory) ?: workingDirectory).toAbsolutePath()
    val real = runCatching { start.toRealPath() }.getOrDefault(start.normalize())
    // A worktree has a .git file, a repository a .git folder.
    return generateSequence(real) { it.parent }.firstOrNull { Files.exists(it.resolve(".git")) } ?: real
}

/** Percent-encoded UTF-8, so that any path fits in a header. */
fun encodeHeader(path: Path): String =
    URLEncoder.encode(path.toString(), Charsets.UTF_8).replace("+", "%20")

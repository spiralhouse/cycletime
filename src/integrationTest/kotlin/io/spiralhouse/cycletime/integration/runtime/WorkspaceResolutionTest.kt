package io.spiralhouse.cycletime.integration.runtime

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.cli.bridge.findWorkspace
import java.nio.file.Files
import java.nio.file.Path

/** Which project a folder belongs to, with real git and with folders that only pretend. */
class WorkspaceResolutionTest : StringSpec({
    lateinit var root: Path

    beforeEach { root = Files.createTempDirectory("cycletime-workspace").toRealPath() }
    afterEach { root.toFile().deleteRecursively() }

    fun git(directory: Path, vararg args: String) {
        val command = listOf(
            "git", "-c", "user.name=t", "-c", "user.email=t@example.invalid", "-c", "commit.gpgsign=false",
            "-c", "protocol.file.allow=always"
        ) + args
        val process = ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { "git ${args.toList()}: $output" }
    }

    fun repository(name: String): Path {
        val folder = Files.createDirectories(root.resolve(name))
        git(folder, "init", "-q")
        git(folder, "commit", "-q", "--allow-empty", "-m", "start")
        return folder
    }

    fun resolve(folder: Path) = findWorkspace(emptyMap(), folder)

    fun write(file: Path, text: String) {
        Files.createDirectories(file.parent)
        Files.writeString(file, text + "\n")
    }

    "a worktree and its subfolders count as the repository; moved worktrees too" {
        val main = repository("main")
        git(main, "worktree", "add", "-q", root.resolve("tree").toString())
        resolve(Files.createDirectories(root.resolve("tree/sub"))) shouldBe main

        git(main, "worktree", "move", "tree", root.resolve("moved").toString())
        resolve(root.resolve("moved")) shouldBe main
    }

    "a worktree of a bare repository counts as that repository" {
        val source = repository("source")
        git(root, "clone", "-q", "--bare", source.toString(), "bare.git")
        git(root.resolve("bare.git"), "worktree", "add", "-q", root.resolve("from-bare").toString())
        resolve(root.resolve("from-bare")) shouldBe root.resolve("bare.git")
    }

    "a submodule and a submodule's worktree keep their own identity" {
        val library = repository("library")
        val app = repository("app")
        git(app, "submodule", "add", "-q", library.toString(), "lib")
        resolve(app.resolve("lib")) shouldBe app.resolve("lib")

        git(app.resolve("lib"), "worktree", "add", "-q", root.resolve("lib-tree").toString())
        resolve(root.resolve("lib-tree")) shouldBe app.resolve(".git/modules/lib")
    }

    "a .git file cannot claim to be another project's worktree" {
        val victim = repository("victim")
        git(victim, "worktree", "add", "-q", root.resolve("victim-tree").toString())
        val unpacked = Files.createDirectories(root.resolve("unpacked"))

        // Borrowing the git directory of one of the victim's real worktrees.
        write(unpacked.resolve(".git"), "gitdir: ${victim.resolve(".git/worktrees/victim-tree")}")
        resolve(unpacked) shouldBe unpacked

        // A git directory of its own that points at the victim, with and without a reference back.
        write(unpacked.resolve(".git"), "gitdir: fake")
        write(unpacked.resolve("fake/commondir"), "../../victim/.git")
        resolve(unpacked) shouldBe unpacked
        write(unpacked.resolve("fake/gitdir"), "../.git")
        resolve(unpacked) shouldBe unpacked
    }

    "a .git that is a link to another worktree's is not believed" {
        val victim = repository("victim")
        git(victim, "worktree", "add", "-q", root.resolve("victim-tree").toString())
        val unpacked = Files.createDirectories(root.resolve("unpacked"))
        Files.createSymbolicLink(unpacked.resolve(".git"), root.resolve("victim-tree/.git"))

        resolve(unpacked) shouldBe unpacked
    }
})

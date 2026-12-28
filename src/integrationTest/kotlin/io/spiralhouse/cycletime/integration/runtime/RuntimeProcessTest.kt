package io.spiralhouse.cycletime.integration.runtime

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture

private fun Bridge.createProject(name: String) = tool("project_create_project") { put("name", name) }
private fun Bridge.projects() = tool("project_list_projects")
private fun Bridge.nextTask(project: String) = tool("session_get_next_task") { put("project", project) }
private fun key(taskAnswer: String) = Regex("\"key\":\"([^\"]+)\"").find(taskAnswer)!!.groupValues[1]

class RuntimeProcessTest : StringSpec({
    lateinit var program: Program

    beforeEach { program = Program() }
    afterEach { program.close() }

    "ten bridges started at once share one server, and it stays up after they leave" {
        val bridges = (1..10).map { CompletableFuture.supplyAsync { program.bridge().initialize() } }.map { it.get() }
        val server = program.server()
        server shouldNotBe null

        bridges.mapIndexed { i, bridge -> CompletableFuture.supplyAsync { bridge.createProject("Parallel $i") } }
            .forEach { it.get() }
        val listed = bridges.first().projects()
        (0..9).forEach { listed shouldContain "\"Parallel $it\"" }

        bridges.forEach { it.close() }
        program.server() shouldBe server
        program.run("status").out shouldContain "process:  ${server!!.first}"

        val second = program.run("serve")
        second.code shouldBe 3
        second.err shouldContain "already running"
    }

    "every acknowledged write survives kill -9, and the session carries on" {
        val bridge = program.bridge().initialize()
        val pids = mutableSetOf<Long>()
        repeat(6) { round ->
            bridge.createProject("Survivor $round")
            pids += program.server()!!.first
            program.killServer()
        }
        val listed = bridge.projects()
        (0..5).forEach { listed shouldContain "\"Survivor $it\"" }
        pids shouldHaveSize 6
        bridge.close()
    }

    "private files are readable by their owner only" {
        program.bridge().initialize().close()
        listOf("token", "session-secret", "server.json").forEach {
            PosixFilePermissions.toString(Files.getPosixFilePermissions(program.home.resolve(it))) shouldBe "rw-------"
        }
        PosixFilePermissions.toString(Files.getPosixFilePermissions(program.home)) shouldBe "rwx------"
        program.token().length shouldBe 64
    }

    "a task held by a killed session goes to the next one at once, offered or in progress" {
        val folder = program.folder("app")
        val setup = program.bridge(folder).initialize()
        setup.createProject("Abandoned")
        listOf("First", "Second").forEach { title ->
            setup.tool("issue_create_issue") {
                put("title", title)
                put("project", "Abandoned")
            }
        }
        setup.close()

        val offered = program.bridge(folder).initialize()
        val task = key(offered.nextTask("Abandoned"))
        // While it lives, nobody else is given its task.
        val other = program.bridge(folder).initialize()
        key(other.nextTask("Abandoned")) shouldNotBe task
        other.close()

        offered.kill()
        val started = program.bridge(folder).initialize()
        val again = started.nextTask("Abandoned")
        key(again) shouldBe task
        again shouldContain "interrupted"
        started.tool("issue_start_issue") { put("id", task) }

        started.kill()
        val after = program.bridge(folder).initialize()
        key(after.nextTask("Abandoned")) shouldBe task

        // Also when the server died with it.
        after.kill()
        program.killServer()
        val rebooted = program.bridge(folder).initialize()
        key(rebooted.nextTask("Abandoned")) shouldBe task
        rebooted.close()
    }

    "a killed session's tasks can be finished or put back by the next one without force" {
        val folder = program.folder("app")
        val doomed = program.bridge(folder).initialize()
        doomed.createProject("Tidied")
        listOf("First", "Second").forEach { title ->
            doomed.tool("issue_create_issue") {
                put("title", title)
                put("project", "Tidied")
            }
        }
        val tasks = listOf("TIDI-1", "TIDI-2")
        tasks.forEach { task -> doomed.tool("issue_start_issue") { put("id", task) } }
        val other = program.bridge(folder).initialize()
        // While it lives they are its own.
        runCatching { other.tool("issue_complete_issue") { put("id", tasks[0]) } }
            .exceptionOrNull()?.message.orEmpty() shouldContain "another session is working on it"
        doomed.kill()

        other.tool("issue_complete_issue") { put("id", tasks[0]) } shouldContain tasks[0]
        other.tool("issue_update_issue") { put("id", tasks[1]); put("status", "todo") } shouldContain "todo"
        other.close()
    }

    "a claim left by a bridge that is gone does not outlive a restart, even if the file is lost" {
        val folder = program.folder("app")
        val first = program.bridge(folder).initialize()
        first.createProject("Rebooted")
        listOf("First", "Second").forEach { title ->
            first.tool("issue_create_issue") {
                put("title", title)
                put("project", "Rebooted")
            }
        }
        val task = key(first.nextTask("Rebooted"))
        // Power cut: nothing gets to say goodbye, and the list of bridges is not to be relied on.
        first.kill()
        program.killServer()
        Files.deleteIfExists(program.home.resolve("clients.json"))

        val next = program.bridge(folder).initialize()
        key(next.nextTask("Rebooted")) shouldBe task
        next.close()
    }

    "a git worktree belongs to its repository's project" {
        val repository = program.folder("repo")
        val worktree = Files.createDirectories(program.root.resolve("repo-wt"))
        val gitDirectory = Files.createDirectories(repository.resolve(".git/worktrees/repo-wt"))
        Files.writeString(gitDirectory.resolve("commondir"), "../..\n")
        Files.writeString(gitDirectory.resolve("gitdir"), "${worktree.resolve(".git")}\n")
        Files.writeString(worktree.resolve(".git"), "gitdir: $gitDirectory\n")

        val bridge = program.bridge(repository).initialize()
        bridge.createProject("Shared")
        bridge.tool("issue_create_issue") {
            put("title", "Only task")
            put("project", "Shared")
        }
        bridge.nextTask("Shared")
        bridge.close()

        program.run("context", directory = worktree).out shouldContain "project \"Shared\""
    }

    "the session hook line is about its own folder, and silent otherwise" {
        val bound = program.folder("bound")
        val unbound = program.folder("unbound")

        val silent = program.run("context", directory = bound)
        silent shouldBe Program.Result(0, "", silent.err)
        program.server() shouldBe null

        val bridge = program.bridge(bound).initialize()
        bridge.createProject("Hooked")
        bridge.tool("issue_create_issue") {
            put("title", "Only task")
            put("project", "Hooked")
        }
        bridge.nextTask("Hooked")
        bridge.close()

        // The hook names the folder on stdin; where it is run from does not matter.
        val answer = program.run("context", input = """{"cwd":"$bound","hook_event_name":"SessionStart"}""")
        answer.code shouldBe 0
        answer.out shouldContain "project \"Hooked\""
        answer.out shouldContain "Only task"
        answer.out.trim().lines() shouldHaveSize 1
        program.run("context", directory = unbound).out shouldBe ""
    }

    "SIGTERM shuts down cleanly and data is still there" {
        val server = program.serve()
        val bridge = program.bridge().initialize()
        bridge.createProject("Kept")

        server.destroy()
        server.onExit().get()
        Files.exists(program.home.resolve("server.json")) shouldBe false

        bridge.projects() shouldContain "\"Kept\""
        bridge.close()
        program.run("stop").out shouldContain "stopped"
        program.run("status").code shouldBe 1
    }

    "backup and restore bring back exactly what was saved, keeping the present data too" {
        val bridge = program.bridge().initialize()
        bridge.createProject("Before")
        val file = program.root.resolve("saved.zip")
        program.run("backup", file.toString()).code shouldBe 0
        bridge.createProject("After")

        val refused = program.run("restore", file.toString())
        refused.code shouldBe 1
        refused.err shouldContain "running"

        program.run("restore", file.toString(), "--stop").out shouldContain "Restored 1 projects"
        val listed = bridge.projects()
        listed shouldContain "\"Before\""
        listed shouldNotContain "\"After\""
        bridge.close()
        Files.list(program.home.resolve("backups")).use { files ->
            files.anyMatch { it.fileName.toString().startsWith("cycletime-pre-restore-") }
        } shouldBe true

        program.run("stop")
        val junk = Files.writeString(program.root.resolve("junk.mv.db"), "not a database")
        program.run("restore", junk.toString()).code shouldBe 1
        program.bridge().initialize().projects() shouldContain "\"Before\""
    }

    "works from a folder with spaces and non-ASCII letters, and picks another port when the usual one is busy" {
        val folder = program.folder("mon projet éè ñ")
        // Hold the usual port, unless something else already does.
        val busy = runCatching { ServerSocket(47821, 1, InetAddress.getByName("127.0.0.1")) }.getOrNull()
        try {
            val builder = program.builder("mcp", directory = folder)
            builder.environment().remove("CYCLETIME_PORT")
            val bridge = program.bridge(builder).initialize()
            bridge.createProject("Accents")
            bridge.nextTask("Accents")
            program.server()!!.second shouldNotBe 47821
            program.run("context", directory = folder).out shouldContain "project \"Accents\""
            bridge.close()
        } finally {
            busy?.close()
        }
    }

    "a locale that cannot spell the folder's name does not stop the bridge" {
        val builder = program.builder("mcp")
        builder.environment()["LC_ALL"] = "C"
        builder.environment()["CLAUDE_PROJECT_DIR"] = program.folder("café").toString()
        program.bridge(builder).initialize().close()
    }

    "stop may be run twice, and a stale server.json never gets another program killed" {
        program.run("stop").code shouldBe 0
        program.bridge().initialize().close()
        program.run("stop").code shouldBe 0
        program.run("stop").code shouldBe 0

        val bystander = ProcessBuilder("sleep", "60").start()
        try {
            Files.writeString(
                program.home.resolve("server.json"),
                """{"pid":${bystander.pid()},"port":1,"version":"0","startedAt":"x"}"""
            )
            program.run("stop").code shouldBe 0
            bystander.isAlive shouldBe true
        } finally {
            bystander.destroyForcibly()
        }
    }

    "metrics count tool calls and sessions without naming anything" {
        val bridge = program.bridge().initialize()
        bridge.createProject("Secret name")
        val metrics = program.http("/metrics", headers = mapOf("Authorization" to "Bearer ${program.token()}")).body()
        metrics shouldContain "tool=\"project_create_project\""
        metrics shouldContain "cycletime_mcp_active_sessions 1.0"
        metrics shouldNotContain "Secret name"
        bridge.close()
    }

    "a backup that cannot be written says so plainly and logs the cause" {
        program.serve()
        val notAFolder = Files.createFile(program.root.resolve("file"))

        val result = program.run("backup", notAFolder.resolve("copy.zip").toString())

        result.code shouldNotBe 0
        result.err shouldContain "could not write the backup to"
        result.err shouldNotContain "Exception"
        result.err shouldNotContain "org.h2"
        Files.readString(program.home.resolve("logs/cycletime.log")) shouldContain "Backup failed"
    }

    "a damaged database or backup says what is wrong and how to get the data back" {
        val bridge = program.bridge().initialize()
        bridge.createProject("Precious")
        bridge.close()
        val saved = program.root.resolve("saved.zip")
        program.run("backup", saved.toString()).code shouldBe 0
        program.run("backup").code shouldBe 0
        program.run("stop")
        val database = program.home.resolve("data/cycletime.mv.db")
        Files.writeString(database, "scrambled ".repeat(2000))

        val broken = program.run("serve")
        broken.code shouldBe 1
        broken.err shouldContain "cannot open its database"
        broken.err shouldContain database.toString()
        val command = Regex("cycletime restore \"([^\"]+)\"").find(broken.err)!!.groupValues[1]

        val junk = Files.writeString(program.root.resolve("junk.zip"), "PK nonsense")
        val refused = program.run("restore", junk.toString())
        refused.code shouldBe 1
        refused.err shouldContain "Cannot restore from $junk: "
        refused.err shouldContain "cycletime restore \"$command\""

        program.run("restore", command).code shouldBe 0
        program.bridge().initialize().projects() shouldContain "\"Precious\""
    }

    "a database made by the previous release is upgraded without losing anything" {
        Files.createDirectories(program.home.resolve("data"))
        val old = javaClass.getResourceAsStream("/upgrade/cycletime-535895e.mv.db")!!
        old.use { Files.copy(it, program.home.resolve("data/cycletime.mv.db")) }

        val bridge = program.bridge().initialize()
        val issues = bridge.tool("issue_list_issues") { put("project", "Upgrade fixture") }
        listOf("Epic one", "Story one", "Subtask 0 unicode éè", "Subtask 1 unicode éè", "Subtask 2 unicode éè")
            .forEach { issues shouldContain it }
        bridge.close()
        Files.list(program.home.resolve("backups")).use { files ->
            files.anyMatch { it.fileName.toString().startsWith("cycletime-pre-migration-") }
        } shouldBe true
    }

    "an old database in the project folder is pointed out, and restore imports it" {
        val folder = program.folder("legacy")
        val old = javaClass.getResourceAsStream("/upgrade/cycletime-535895e.mv.db")!!
        old.use { Files.copy(it, folder.resolve("cycletime.mv.db")) }

        val bridge = program.bridge(folder)
        bridge.request("initialize").toString() shouldContain "cycletime restore"
        bridge.close()
        program.run("stop")

        program.run("restore", folder.resolve("cycletime.mv.db").toString()).out shouldContain "Restored 2 projects"
        val again = program.bridge(folder)
        again.request("initialize").toString() shouldNotContain "cycletime restore"
        again.close()
    }

    "the protocol: batches, bad input and notifications" {
        val bridge = program.bridge().initialize()
        bridge.send("this is not json")
        bridge.reply("null").toString() shouldContain "-32700"
        bridge.send("""[{"jsonrpc":"2.0","id":"a","method":"ping"},{"jsonrpc":"2.0","method":"notifications/x"}]""")
        // Both are worked on side by side, so either answer may come first.
        bridge.request("ping").toString() shouldContain "\"result\""
        bridge.reply("\"a\"").toString() shouldContain "\"result\""
        bridge.close()

        // All it wrote: the batch is answered in one array, and nothing answers its notification.
        val written = bridge.lines.map(Json::parseToJsonElement)
        written shouldHaveSize 4 // initialize, the parse error, the batch, ping
        written.filterIsInstance<JsonArray>().single().map { it.jsonObject.getValue("id").toString() } shouldBe
            listOf("\"a\"")
    }

    "the dashboard link signs a browser in once, and other sites cannot use it" {
        program.serve()
        val link = program.run("dashboard", "--no-open").out.lines().first { it.startsWith("http") }
        val path = link.substringAfter("//").let { "/" + it.substringAfter('/') }

        val signedIn = program.http(path)
        signedIn.statusCode() shouldBe 302
        val setCookie = signedIn.headers().firstValue("set-cookie").get()
        setCookie shouldContain "HttpOnly"
        setCookie shouldContain "SameSite=Strict"
        program.http(path).statusCode() shouldNotBe 302

        val cookie = mapOf("Cookie" to setCookie.substringBefore(';'))
        program.http("/api/v1/dashboard", headers = cookie).statusCode() shouldBe 200
        program.http("/api/auth/codes", "POST", cookie).statusCode() shouldNotBe 200
        program.http("/auth/logout", "POST", cookie + ("Origin" to "http://localhost:3000")).statusCode() shouldBe 403
        program.http("/api/v1/projects", "POST", cookie + ("Origin" to "http://localhost:3000")).statusCode() shouldBe 403
    }
})

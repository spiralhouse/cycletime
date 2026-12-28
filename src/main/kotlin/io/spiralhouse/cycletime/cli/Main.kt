package io.spiralhouse.cycletime.cli

import io.spiralhouse.cycletime.cli.bridge.McpBridge
import io.spiralhouse.cycletime.cli.bridge.ServerStarter
import io.spiralhouse.cycletime.cli.bridge.findWorkspace
import io.spiralhouse.cycletime.domain.services.BuildInfo
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import java.io.FileDescriptor
import java.io.FileOutputStream
import kotlin.system.exitProcess

private val USAGE = """
    Usage: cycletime <command>

      serve                 run the server in the foreground (the default)
      mcp                   connect an agent over stdin/stdout, starting the server if needed
      status | stop         look at or stop the background server
      dashboard [--no-open] print a one-time sign-in link to the local dashboard
      backup [file]         save a copy of the data
      restore <file> [--stop]
                            put a copy back (the present data is saved first)
      context               one line about this folder's project
      version               print the version
""".trimIndent()

// Nothing here may load logging or the server: `mcp` must start fast and keep stdout clean.
fun main(args: Array<String>) {
    val command = args.firstOrNull() ?: "serve"
    val rest = args.drop(1)
    val code = try {
        run(command, rest)
    } catch (e: Exception) {
        System.err.println("CycleTime: ${e.message ?: e}")
        EXIT_ERROR
    }
    exitProcess(code)
}

private fun run(command: String, args: List<String>): Int {
    if (command == "version" || command == "--version") {
        println(BuildInfo.version)
        return 0
    }
    if (command == "help" || command == "--help" || command == "-h") {
        println(USAGE)
        return 0
    }
    val home = DataHome.resolve()
    System.setProperty("cycletime.log.dir", home.logs.toString())
    // Another logging set-up, such as logback-prod.xml for JSON lines.
    System.getenv("LOGBACK_CONFIGURATION_FILE")?.takeIf { it.isNotBlank() }
        ?.let { System.setProperty("logback.configurationFile", it) }
    return when (command) {
        "serve" -> serve(daemon = "--daemon" in args)
        "mcp" -> mcp(home)
        "status" -> status(home)
        "stop" -> stop(home)
        "dashboard" -> dashboard(
            home,
            open = "--no-open" !in args && System.getenv("CYCLETIME_NO_BROWSER") == null
        )
        "context" -> context(home, System.`in`, System.out)
        "backup" -> backup(home, args.firstOrNull())
        "restore" -> restore(home, args)
        else -> extensionCommands[command]?.run(args, home.prepare(), System.`in`, System.out) ?: run {
            System.err.println("Unknown command: $command\n\n$USAGE")
            EXIT_USAGE
        }
    }
}

private fun mcp(home: DataHome): Int {
    // stdout carries the protocol and nothing else, whatever a library may print.
    val protocol = FileOutputStream(FileDescriptor.out)
    System.setOut(System.err)
    val log: (String) -> Unit = { System.err.println("CycleTime: $it") }
    McpBridge(home, ServerStarter(home, BuildInfo.version, log), findWorkspace(), System.`in`, protocol, log).run()
    return 0
}

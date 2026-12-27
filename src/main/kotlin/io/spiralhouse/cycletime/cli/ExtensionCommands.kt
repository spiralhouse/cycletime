package io.spiralhouse.cycletime.cli

import io.spiralhouse.cycletime.infrastructure.config.DataHome
import java.io.InputStream
import java.io.PrintStream

/** A subcommand added by a feature. Returns the process exit code. */
fun interface ExtensionCommand {
    fun run(args: List<String>, home: DataHome, input: InputStream, out: PrintStream): Int
}

/** One line per feature subcommand: `"name" to ExtensionCommand { args, home, input, out -> ... }`. */
val extensionCommands: Map<String, ExtensionCommand> = mapOf()

package dev.npn.cli

import dev.npn.core.settings.CliAccess

/**
 * The agent skill `skill` prints: a hand-written preamble (what a library is, how to work, the
 * rules), then a reference generated from the command tree, each command with the very text its
 * `--help` prints and its examples. So the skill cannot describe a command or an option that is not
 * there. It lists what [CliAccess] allows now; the rest is one sentence, unless all is asked for.
 */
internal object Skill {
    private const val PREAMBLE = "skill-preamble.md"

    fun render(
        mode: CliAccess,
        install: CliInstall,
        all: Boolean,
    ): String {
        val entries = CommandCatalog.entries()
        val (writes, reads) = entries.partition { it.command is WriteCommand<*> }
        val showWrites = all || mode.writes
        return buildString {
            append(preamble(mode, install))
            append("\n## Commands that read\n\n")
            reads.forEach { append(section(it)) }
            append("## Commands that change the library\n\n")
            if (showWrites) {
                if (!mode.writes) append("Not allowed now: each exits with 4 until the user allows changes.\n\n")
                writes.forEach { append(section(it)) }
            } else {
                append("Not allowed now. ")
                append(writes.joinToString(", ") { "`${it.path}`" })
                append(" exist and exit with 4 until the user allows changes in the app ")
                append("(Settings > Security > Command line). `$PROGRAM skill --all` describes them.\n")
            }
        }
    }

    private fun section(entry: CommandCatalog.Entry): String =
        buildString {
            append("### `${entry.path}`\n\n")
            append("```\n")
            append(
                entry.command
                    .getFormattedHelp(null)
                    .orEmpty()
                    .trim(),
            )
            append("\n```\n\n")
            if (entry.command.examples.isNotEmpty()) {
                entry.command.examples.forEach { append("- `$PROGRAM ${it.args}`: ${it.what}\n") }
                append("\n")
            }
        }

    private fun preamble(
        mode: CliAccess,
        install: CliInstall,
    ): String {
        val text =
            checkNotNull(Skill::class.java.getResourceAsStream(PREAMBLE)) { "Missing resource $PREAMBLE" }
                .use { it.readBytes().decodeToString() }
        return text
            .replace("{{ACCESS}}", accessText(mode))
            .replace("{{INVOCATION}}", invocationText(install))
            .replace("{{VERSION}}", install.version)
            .replace("{{PROGRAM}}", PROGRAM)
    }

    private fun accessText(mode: CliAccess): String =
        when (mode) {
            CliAccess.OFF -> {
                "**Access is off now.** Every command but `status`, `skill`, `version` and `help` exits with 3 " +
                    "until the user turns it on in the app: Settings > Security > Command line. Ask them to; " +
                    "you cannot."
            }

            CliAccess.READ_ONLY -> {
                "**Access is read-only now.** You can list, search, read and export. Commands that change " +
                    "the library exit with 4 until the user allows changes in the app: " +
                    "Settings > Security > Command line."
            }

            CliAccess.READ_WRITE -> {
                "**Access is on, and changes are allowed.** Every change you make is the user's own: it " +
                    "syncs to their other devices. Use `--dry-run` first."
            }
        }

    private fun invocationText(install: CliInstall): String =
        if (install.invocation == PROGRAM) {
            "Commands are written as `$PROGRAM <command>`."
        } else {
            "Commands are written as `$PROGRAM <command>` below. **On this computer, run them as " +
                "`${install.invocation} <command>`.**"
        }
}

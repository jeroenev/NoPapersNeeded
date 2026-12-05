package dev.npn.cli

import dev.npn.core.settings.CliInstall

/**
 * The agent skill `skill` prints: a hand-written preamble (what a library is, how to work, the
 * rules), then a reference generated from the command tree, each command with the very text its
 * `--help` prints and its examples. So the skill cannot describe a command or an option that is not
 * there. It is the same whatever the settings allow: `status` says that at the time, and the
 * preamble tells the agent to ask it, so a skill installed once stays right when the user changes
 * the setting.
 */
internal object Skill {
    private const val PREAMBLE = "skill-preamble.md"

    fun render(install: CliInstall): String {
        val (writes, reads) = CommandCatalog.entries().partition { it.command is WriteCommand<*> }
        return buildString {
            append(preamble(install))
            append("\n## Commands that read\n\n")
            reads.forEach { append(section(it)) }
            append("## Commands that change the library\n\n")
            append("Each exits with 4 unless `status` says `\"access\": \"READ_WRITE\"`. ")
            append("Its `--dry-run` only reads, so it works with `READ_ONLY` too.\n\n")
            writes.forEach { append(section(it)) }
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

    private fun preamble(install: CliInstall): String {
        val text =
            checkNotNull(Skill::class.java.getResourceAsStream(PREAMBLE)) { "Missing resource $PREAMBLE" }
                .use { it.readBytes().decodeToString() }
        return text
            .replace("{{INVOCATION}}", invocationText(install))
            .replace("{{VERSION}}", install.version)
            .replace("{{PROGRAM}}", PROGRAM)
    }

    private fun invocationText(install: CliInstall): String =
        if (install.invocation == PROGRAM) {
            "Commands are written as `$PROGRAM <command>`."
        } else {
            "Commands are written as `$PROGRAM <command>` below. **On this computer, run them as " +
                "`${install.invocation} <command>`.**"
        }
}

package dev.npn.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.command.CoreSuspendingNoOpCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.obj
import com.github.ajalt.clikt.core.subcommands
import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.CliInstall

/** The name the command line goes by in its own help; a package may start it under another. */
internal const val PROGRAM = CliInstall.PROGRAM

/** The top of the command tree. Run without a command, it prints the help. */
internal class RootCommand : CoreSuspendingNoOpCliktCommand(PROGRAM) {
    override val printHelpOnEmptyArgs = true

    override fun help(context: Context): String =
        "Read, and when the app's settings allow it change, your No Papers Needed library.\n\n" +
            "Off until turned on in the app ($ACCESS_SETTING). " +
            "Run \"$PROGRAM skill\" for a guide written for an AI agent."
}

/**
 * `status`: what the command line may do here, and how the library is doing. While access is off, or
 * no library is set up, it runs in the command's own process ([runCli]) and says so.
 */
internal class StatusCommand :
    NpnCommand(
        "status",
        "Show whether command-line access is on and may change the library, and the library's counts.",
        listOf(Example("status --json", "Check access and the library before anything else.")),
    ) {
    override suspend fun run() {
        val base = StatusJson(version = cli.install.version, access = cli.mode.wire, host = cli.host.wire)
        var problem: CliFailure? = null
        val status =
            if (!cli.mode.enabled) {
                base
            } else {
                try {
                    cli.gate.reading { library ->
                        val counts = library.counts()
                        base.copy(
                            library = library.root.toString(),
                            writeBlock = library.writeBlock()?.wire,
                            documents = counts.liveDocuments,
                            trashed = counts.trashedDocuments,
                            missing = counts.missingDocuments,
                            tags = counts.tags,
                            ocrPending = counts.ocrQueue,
                        )
                    }
                } catch (e: CliFailure) {
                    problem = e
                    base.copy(libraryError = e.message)
                }
            }
        emit(StatusJson.serializer(), status) { printStatus(it) }
        // The status is printed all the same; the exit code and stderr say why the library is not in it.
        problem?.let { throw it }
    }

    private fun TextOutput.printStatus(status: StatusJson) {
        line("No Papers Needed ${status.version}")
        line("  command-line access: ${accessText()}")
        status.library?.let { line("  library: $it") }
        line("  run by: ${hostText()}")
        status.documents?.let {
            line(
                "  documents: $it (${status.trashed} in the trash, ${status.missing} missing, " +
                    "${status.ocrPending} waiting for OCR)",
            )
        }
        status.writeBlock?.let { line("  the library refuses changes now: $it") }
    }

    private fun hostText(): String =
        when (cli.host) {
            Host.APP -> {
                "the open app"
            }

            Host.HEADLESS -> {
                "the app in the background (it quits after ${HeadlessHost.IDLE.inWholeMinutes} minutes without a command)"
            }

            Host.COMMAND -> {
                "this command, without the library"
            }
        }

    private fun accessText(): String =
        when (cli.mode) {
            CliAccess.READ_WRITE -> "on, may change the library"
            CliAccess.READ_ONLY -> "on, read-only"
            CliAccess.OFF -> "off (turn it on in the app: $ACCESS_SETTING)"
        }
}

/** `version`: the app's version. */
internal class VersionCommand : LocalCommand("version", "Print the app's version.") {
    override suspend fun run() =
        emit(VersionJson.serializer(), VersionJson(version = cli.install.version)) {
            line(it.version)
        }
}

/** `help`: the same text as `--help`. */
internal class HelpCommand : LocalCommand("help", "Show this help.") {
    override suspend fun run(): Unit = throw PrintHelpMessage(currentContext.parent ?: currentContext)
}

/** `skill`: the agent skill, generated from this command tree ([Skill]). */
internal class SkillCommand :
    LocalCommand(
        "skill",
        "Print a skill (SKILL.md) that teaches an AI agent to use this command line.",
        listOf(Example("skill > ~/.claude/skills/no-papers-needed/SKILL.md", "Install the skill for an agent.")),
    ) {
    override suspend fun run() =
        emit(SkillJson.serializer(), SkillJson(skill = Skill.render(cli.install))) {
            print(it.skill)
        }
}

/**
 * The whole command tree, new for each invocation (a command holds its parsed arguments). The one
 * list of commands: the parser, `--help` and the skill all read it. Bound to [context] when it is to
 * run; unbound for a reader of the tree alone.
 */
internal fun commandTree(context: CliContext? = null): RootCommand =
    RootCommand()
        .subcommands(
            StatusCommand(),
            ListCommand(),
            SearchCommand(),
            ShowCommand(),
            TextCommand(),
            PathCommand(),
            ExportCommand(),
            TagsCommand(),
            FieldsCommand(),
            ViewsCommand(),
            ImportCommand(),
            GroupCommand(
                "tag",
                "Add a tag to documents, or remove one.",
            ).subcommands(TagAddCommand(), TagRemoveCommand()),
            SetCommand(),
            MarkCommand(),
            renameCommand(),
            moveCommand(),
            TrashCommand(),
            RestoreCommand(),
            RescanCommand(),
            SkillCommand(),
            VersionCommand(),
            HelpCommand(),
        ).context {
            if (context != null) {
                obj = context
                echoMessage = { _, message, newline, err -> context.io.echo(message.toString(), newline, err) }
            }
        }

/** Every command of the tree that does something, for a reader of the tree alone: the skill, and tests. */
internal object CommandCatalog {
    /** One command with the words that reach it (`tag add`), its help bound to its place in the tree. */
    class Entry(
        val path: String,
        val command: NpnCommand,
    )

    fun entries(): List<Entry> {
        val root = commandTree()
        val rootContext = root.resetContext(null)
        return root.registeredSubcommands().flatMap { child -> entriesUnder(child, rootContext, "") }
    }

    private fun entriesUnder(
        command: CoreSuspendingCliktCommand,
        parent: Context,
        prefix: String,
    ): List<Entry> {
        val context = command.resetContext(parent)
        val path = prefix + command.commandName
        return if (command is NpnCommand) {
            listOf(Entry(path, command))
        } else {
            command.registeredSubcommands().flatMap { entriesUnder(it, context, "$path ") }
        }
    }
}

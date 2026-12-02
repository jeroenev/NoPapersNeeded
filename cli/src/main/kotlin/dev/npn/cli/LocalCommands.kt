package dev.npn.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.obj
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option

/** The name the command line goes by in its own help; a package may start it under another. */
internal const val PROGRAM = "no-papers-needed"

/** The top of the command tree. Run without a command, it prints the help. */
internal class RootCommand : CoreSuspendingCliktCommand(PROGRAM) {
    override val printHelpOnEmptyArgs = true

    override fun help(context: Context): String =
        "Read, and when the app's settings allow it change, your No Papers Needed library.\n\n" +
            "Off until turned on in the app (Settings > Security > Command line). " +
            "Run \"$PROGRAM skill\" for a guide written for an AI agent."

    override suspend fun run() = Unit
}

/** `status`: what the command line may do here, and how the library is doing. Works while access is off. */
internal class StatusCommand :
    LocalCommand(
        "status",
        "Show whether command-line access is on, and the library's counts.",
        listOf(Example("status --json", "Check access and the library before anything else.")),
    ) {
    override val readsLibrary = true

    override suspend fun run() {
        val base = StatusJson(version = cli.install.version, access = cli.mode.name, host = cli.host.name)
        var problem: String? = null
        val status =
            if (!cli.mode.enabled) {
                base
            } else {
                try {
                    cli.gate.reading { library ->
                        val counts = library.counts()
                        base.copy(
                            library = library.root.toString(),
                            writeBlock = library.writeBlock()?.name,
                            documents = counts.liveDocuments,
                            trashed = counts.trashedDocuments,
                            missing = counts.missingDocuments,
                            tags = counts.tags,
                            ocrPending = counts.ocrQueue,
                        )
                    }
                } catch (e: CliFailure) {
                    problem = e.message
                    base
                }
            }
        emit(StatusJson.serializer(), status) { printStatus(it) }
        problem?.let { cli.io.err.println(it) }
    }

    private fun java.io.PrintStream.printStatus(status: StatusJson) {
        println("No Papers Needed ${status.version}")
        println("  command-line access: ${accessText(status.access)}")
        status.library?.let { println("  library: $it") }
        println("  run by: ${hostText(status.host)}")
        status.documents?.let {
            println(
                "  documents: $it (${status.trashed} in the trash, ${status.missing} missing, " +
                    "${status.ocrPending} waiting for OCR)",
            )
        }
        status.writeBlock?.let { println("  the library refuses changes now: $it") }
    }

    private fun hostText(host: String): String =
        when (host) {
            Host.APP.name -> {
                "the open app"
            }

            Host.HEADLESS.name -> {
                "the app in the background (it quits after ${HeadlessHost.IDLE.inWholeMinutes} minutes without a command)"
            }

            else -> {
                "this command (the app is closed)"
            }
        }

    private fun accessText(access: String): String =
        when (access) {
            "READ_WRITE" -> "on, may change the library"
            "READ_ONLY" -> "on, read-only"
            else -> "off (turn it on in the app: Settings > Security > Command line)"
        }
}

/** `version`: the app's version. */
internal class VersionCommand : LocalCommand("version", "Print the app's version.") {
    override suspend fun run() =
        emit(VersionJson.serializer(), VersionJson(version = cli.install.version)) {
            println(it.version)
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
    private val all by option(
        "--all",
        help = "Describe every command, also those the settings do not allow now.",
    ).flag()

    override suspend fun run() {
        cli.io.out.print(Skill.render(cli.mode, cli.install, all))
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
                echoMessage = { _, message, newline, err ->
                    val stream = if (err) context.io.err else context.io.out
                    if (newline) stream.println(message) else stream.print(message)
                }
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

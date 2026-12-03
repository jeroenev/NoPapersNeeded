# The command line

A command line for the desktop app, so a script or an AI agent can read the library and, when the
user allows it, change it. Off by default; turned on in Settings > Security > Command line;
read-only unless the user also allows changes; `skill` prints an agent skill that describes the
commands. Why it is built this way, and what was left out: [ADR 0001](adr/0001-command-line.md).

```
no-papers-needed list --untagged --json
no-papers-needed show 7f3a9c12 --text
no-papers-needed tag add invoice 7f3a9c12 --dry-run
no-papers-needed skill
```

Code: the `cli` module (`dev.npn.cli`, JVM, over `core` alone). `desktopApp`'s `main(args)` runs
it when there are arguments, before any window class loads, so it needs no display.

## 1. Starting it

| Package | Command |
|---|---|
| deb, rpm | `/opt/no-papers-needed/bin/no-papers-needed …` (no `PATH` link yet) |
| AppImage | `./No_papers_needed-x86_64.AppImage …` |
| Flatpak | `flatpak run io.github.jeroenev.NoPapersNeeded …` |
| uber-jar | `java -jar no-papers-needed-….jar …` |

The Settings section and `skill` show the line for the install that runs (`CliInstall.detect`:
`FLATPAK_ID`, `APPIMAGE`, jpackage's `jpackage.app-path`, or the jar). The Flatpak sandbox sees only
`xdg-documents`, so `import -` (a PDF on stdin) and `export … -o -` (on stdout) exist for it.
Windows has no command line yet: the jpackage launcher has no console, and the Settings section is
hidden there.

## 2. The setting

`SettingsSnapshot.cliAccess` (`OFF`, `READ_ONLY`, `READ_WRITE`) in `settings.properties`: this
device's decision, never journal data. Two switches in Settings > Security; more access asks for
the PIN first while the app lock is on, less never does. The command line reads the setting and
never writes it. It is a consent switch and a guard against accidents, not a security boundary: a
program running as the user can read the PDFs without it.

Read-only means that no command changes a document, its metadata or the library's settings, and
that `export` refuses a target inside the library folder. Opening the library still does what
opening it does in the app (the publication probe in `.npn/tmp`, upgrades after an app update), and
the index and `device.db` outside the library are written as always.

## 3. Who runs a command

One executor, `CliHost.execute`, and two hosts, both the app. The command's process is a client of
the one that has the library, and never opens the library itself:

| Host | When | `status` says |
|---|---|---|
| The open app (`AppCommandLine`) | The app runs and access is on: it listens on the socket. | `APP` |
| The app in the background (`HeadlessHost`) | The app is closed: the first command that needs the library starts it. | `HEADLESS` |

`version`, `skill`, help, and `status` while access is off or no library is set up (or its folder is
gone) run in the command's own process, which then says `COMMAND`; they need no library
(`CliHost.readsLibrary`, and `runCli`'s look at the settings). A command that needs the library
where no host can run (a build that knows no launcher, a background process that could not start or
ended before it answered, a filesystem that cannot lock) says why and exits 1: open the app, then
run it again.

**The app in the background** is this install started again with `--headless`: the AppImage file
(`$APPIMAGE`, not the launcher inside the command's own mount), the jpackage launcher, `java -jar`
for the jar, or the launcher inside the Flatpak's sandbox (`/app/bin`), which leaves a process
running when the command ends. It runs in a session of its own (`setsid`), with stdin, stdout and
stderr on `/dev/null` and the data folder as its working folder, so neither Ctrl-C in the terminal
nor a pipe the command writes to reaches it. It gets the command's environment without
`_JPACKAGE_LAUNCHER`, which jpackage's launcher sets for its own JVM: a launcher started with it
passes `--headless` to the JVM, which refuses it (`ProcessLauncher`). It logs to `npn.log`.

- It takes the lock, listens on the socket at once, then opens and starts the library as the app
  does and waits for the initial rescan, so a command reads the folder as it is (a fresh index
  included). A command that arrives meanwhile waits in it, and is told `Opening the library in the
  background...` on stderr after 1.5 s (not with `--json`); after 3 minutes it gives up with exit 10
  (busy: run it again). Where it cannot listen (no socket), it quits at once. A library that does
  not open is said to the commands that wait (exit 5, `status` names it), and it quits 5 s later.
- It does the app's local work (rescan, folder watch, OCR with the local engine) and none of what
  waits for the app: no cloud sync (no rclone process), no mail check (`UnsupportedMailTransport`),
  and no AI nobody asked for here (`SessionSettings.holdUnattendedAi`: no automatic vision OCR, no
  enrichment drain, no queued edit run, each waiting as for a reached spending limit; what OCR reads
  is still queued for enrichment).
- It quits after 5 minutes with no client connected and no OCR running, or when the app starts and
  sends `HANDOVER` on the socket: it takes no more commands, lets those it runs finish, closes the
  library, and only then stops listening and frees the lock. A handover during the opening stops the
  opening. Once handed over, a command whose client keeps it waiting for 10 s fails: one waiting
  for stdin left at a terminal, or writing output nobody reads (a pager left open), so neither keeps
  the app waiting. A command of another protocol (a build installed since) makes it quit the same
  way, for the command to start its own build's.
- SIGTERM and SIGINT stop the commands it runs and close the library first (a shutdown hook,
  `closingOnShutdown`), still answering on the socket meanwhile.

## 4. The locks

Two lock files in the app data folder, both `fcntl` locks the OS drops with the process. Each
process opens each file once and never closes it (`LockFiles`): on Linux, closing any descriptor of
a file drops every lock the process holds on it.

- **`instance.lock`**: who has the library (`ProcessLock`): the app, or the app in the background.
  It says nothing about its holder. The holder listens on the socket from the moment it has the lock
  until it lets go (the app while its command line is on), and answers a `HANDOVER` with which it
  is. Only a process that holds `start.lock` claims it: the app, the app in the background a
  command started, and that command, for a moment, to see that the library is free before it starts
  one; nothing else takes it just to look.
- **`start.lock`**: who may take the library, or start the app in the background, now
  (a `ProcessLock` too). A command holds it from finding the library free, through starting the app in the
  background, until that process answers on the socket (or ends). The app holds it from its first
  look until it has the library (`AppStart`). So no two commands start one, none starts one in the
  moment a handover frees the library, and the app does not claim while a command is starting one.

What each process does with what it finds, once `start.lock` is its own:

| Process | Library free | Held, answers `APP` | Held, answers `HEADLESS` | Held, nobody listens |
|---|---|---|---|---|
| The app (`AppStart`) | Takes it. | Says it is already open, and quits. | Asked for a handover on every look; waits, 2 s quietly, then with a window that says a command has the library (Cancel quits). | Waits 5 looks (1 s), then says it is already open (an app whose command line is off, or an older build), and quits. |
| A command (`ReachRule`) | Starts the app in the background. | (Ran on it.) | (Ran on it.) | Waits up to 10 s for it to listen, then exit 9: the app's command line is off. |

A command asks the socket first, and looks at the locks only where nobody answers. A host that takes
the connection and closes it before it starts the command (it runs 8 already, or hands the library
over) is waited for. A command waits up to 3 minutes in all: then `The app did not take the command
in time` (exit 10) after a busy host, else `The app did not answer in time` (exit 1). The command's
whole row is one rule, `ReachRule` (`Reach.kt`), which `ReachRuleTest` checks look by look;
`reachHost` is the one loop that asks the socket, looks and does what it says.
Every process waits 200 ms between looks (`ProcessLock.LOOK`). On a filesystem that cannot lock,
a command never starts the app in the background, and the background process refuses to run; the
app runs unguarded, as it did before the lock.

## 5. The socket

`cli/cli.sock` in the app data folder; where that path is longer than a socket's 107 bytes,
`<runtime dir>/no-papers-needed-<digest of the data folder>/cli.sock`. The runtime dir is
`$XDG_RUNTIME_DIR`, or `/run/user/<uid>` where the variable is unset (cron, `su`), and in a Flatpak
its `app/<id>` folder, which the app's sandboxes share. The folder is made owner-only (one another
user owns is refused) and each client's user is checked (`SO_PEERCRED`).

Frames of `[type][length][bytes]`, `PROTOCOL` 3 (`Socket.kt`), read and written straight on the
channel (`ChannelInput`, `ChannelOutput`): before Java 19, the streams `Channels` makes of one channel
share a lock, so a read waiting for the peer would block every write.

1. The client sends `REQUEST` (protocol, argv, working folder), or the starting app `HANDOVER`,
   which the host answers with `HOLDER` (`A` the app, `H` the app in the background, which then
   hands over). The host reads every connection's first frame at once (up to 32 connections), so a
   handover gets through while every command slot is busy.
2. The host waits for the library if the command needs it (30 s in the app, 3 minutes in the
   background, then `ERR` and `EXIT` 10: busy), then sends `ACCEPTED`: the command starts now. A
   connection that ends before `ACCEPTED` ran nothing, and the client asks again (a handover, or a
   ninth command while 8 run); one that ends after it fails the command (exit 1).
3. `OUT` and `ERR` carry the output, `NEED_STDIN` asks for stdin the first time the command reads it
   (the client then sends `STDIN` frames of at most 64 KiB, an empty one ending it; the host refuses
   a larger one and buffers at most 16), and `EXIT` the exit code.

A client that goes away (Ctrl-C) stops its command in the host; turning access off, or down to
read-only, stops every command the app runs. A client whose stdout fails stops: on a pipe or a
socket, whose reader then ended (`| head`), it is exit 141, silently, as SIGPIPE would; any other
failure (a full disk) is said, and exit 1. The open app tells a client of another protocol to
restart the app; the app in the background quits for it (section 3).

## 6. Commands

Document arguments are a full id (SHA-256) or a prefix of at least 8 hex digits that one document
alone has (an index query, `LibraryReads.docIdsWithPrefix`; a prefix several have is refused with
up to five of their ids, and `...` when there are more, by a range on the index's primary key); `-` reads ids from stdin, one per line. A document
given twice is one item. A deleted document is no document; the metadata writes leave a trashed one
as it is ("in the trash"). An argument that is no id at all (not hex, under 8 digits) is a usage
error before anything runs. `show`, `text`, `rename`, `move` and `export -o` take one document: more
(`-` reading several) is a usage error, an id that names none exit 6. A command over several
documents (the writes, `path`, `export --dir`) reports an id that names none, or several, as a
`failed` item, with the id as given, and does the rest (exit 7); exit 6 only when none was found.

Reads: `status`, `list`, `search`, `show`, `text`, `path`, `export`, `tags`, `fields`, `views`.
`list` options are `LibraryFilter` one to one (`--tag`, `--any-tag`, `--not-tag`, `--untagged`,
`--inbox`, `--reviewed`, `--unreviewed`, `--field`, `--from`, `--to`, `--missing-field`, `--folder`,
`--view`, `--trashed`, `--sort`, `--asc`, `--desc`, `--limit`, `--offset`, `--ids`); opposite flags
together, an empty `--field`, `--from` or `--to` value, and a filter or sort with `--trashed` (the
trash lists whole, last trashed first) are usage errors, and `--limit 0` is everything, in `search`
and `fields` too. A tag filter (`--tag`, `--any-tag`, `--not-tag`, and a `--view`'s) names the tag as
the library spells it in whatever case it is given, as `tag add` does (`TagNames`), so a list piped
into a write names the documents the write would. A blank search (`search " "`, `-q " "`) is a usage
error, not the whole library.

Mistakes Clikt can see are usage errors (exit 2) at parse time, before the library is asked for and
before stdin is read: a negative `--limit` or `--offset` (`restrictTo`), a value-taking option whose
value starts with `--` (`--tag --json` lost its value: `textValue()`), a value that is no `key=value`,
and a field given twice (`--field`, `--from`, `--to`, `--set`, `set`'s arguments; keys compared as the
registry does). `export` without `--dir` or `-o` is a usage error before an id is looked up. With `-q`, `list` lists best match first; a sort asked for (`--sort`, `--asc`,
`--desc`, or a `--view`'s) orders the matches instead: `list` asks for the matches, then for those
ids sorted, since core orders a query's results by rank whatever the sort. `export`
writes one document to `-o <file>` or stdout (`-o -`), or several to `--dir`, never into the
library folder (any existing folder on the target's path that is the library's, however reached).
`status` names the access mode, and why a library that is set does not open (`libraryError`,
exit 5). `views --json` names a view's filter and sort as `list`'s options do.

Writes (read-write mode): `import`, `tag add`, `tag remove`, `set`, `mark`, `rename`, `move`,
`trash`, `restore`, `rescan`. Each takes explicit documents, `--dry-run`, and `--yes` above 25
documents (counted as the documents it would change; without `--yes`, exit 11). A dry run asks only to read, so it works in read-only mode too. Not offered: delete for
good, bake in place, tag and field administration, library settings, anything that spends on AI
(ADR 0001).

How read-only holds: a read command is compiled against `LibraryReads`; only `LibraryGate.writing`
hands out a `LibraryWrites`, and only in read-write mode; only `SessionLibrary.kt` and the hosts see
a `LibrarySession` (`CommandBoundaryTest`). Tests run every read command over a library whose files
are hashed before and after, and every write command in read-only mode.

Output is English. `--json` prints one object with `"schema": 1` (`Output.kt`), errors as
`{"error": {"code", "message"}}` on stderr, and nothing else on either stream (`skill --json` too:
`{"skill": ...}`). A command prints only through `NpnCommand.emit` (`CliOutputTest` checks the sources);
its text goes through `TextOutput`, which shows each control character but a newline and a tab as
`\x1b` (`terminalSafe`), so a title, tag or text cannot drive the terminal. `export`'s PDF bytes are
written as they are. An enum's value on the wire (`ocr`, a history `origin`,
`access`, `host`, `writeBlock`, an error's `code`) is spelled in `Output.kt` (`wire`), one `when`
over the constants, so a rename in core does not change it. Exit codes (`Exit`): 0 done, 1 failed,
2 usage, 3 access off, 4 needs read-write, 5 no library, 6 no such document, 7 some failed, 8 the
library refuses writes, 9 the app has the library and its command line is off, 10 the library is
busy for now (the app is still opening it, or took no command in time: run the command again), 11 more than
25 documents without `--yes`, 141 stdout's reader ended.

A write reports every item by its `id` (done, unchanged, failed, or not tried once the library
refuses changes) and logs the command and its counts, never a name. Any item the library refused,
or did not let the command try, makes the exit 8, whatever the others did: such a result carries
the refusal (`ResultJson.refusedBy`, not on the wire), and the items and transactions after it are
not tried. `tag add` keeps the
library's spelling of a tag, and `tag remove` takes off each document's own. `set` writes only the
values a document does not have (one it has already is `unchanged`, "is so already", and writes no
event); `--fill-only` plans and reports only the fields a document lacks, and refuses a clear
(`key=`) as a usage error. `rename` to a name that keeps nothing is a usage error.

## 7. The skill

`skill` prints a `SKILL.md`: a hand-written preamble (`resources/dev/npn/cli/skill-preamble.md`:
the vocabulary, the exit codes, and the conduct an agent needs, untrusted document text above all)
and a reference generated from the command tree, for every command whatever the mode, so a copy an
agent installed stays true when the user changes it; the agent reads the mode from `status`.
`SkillTest` parses every example with the real parser and compares the output with the committed
`cli/src/test/resources/skill/SKILL.md` (`NPN_SKILL_GOLDEN=1` rewrites it).

## 8. Measurements

On a copy of a real library (389 documents, 211 MB, 1297 OCR sidecars), on a developer laptop
running other builds. Median wall time per command.

| | Time |
|---|---|
| Any command the app or the app in the background runs (`list`, `search`, `show`, `text`, `tags`, `export`, `status`) | 0.29 to 0.4 s |
| The same, through the `.AppImage` file rather than its extracted `AppRun` (FUSE mount) | up to 1 s more |
| The first command with the app closed, on a fresh index (starts the background process, rescans every file, reads the OCR sidecars) | 4.8 s |
| The app started while the background process runs, until the app has the library | 0.5 to 0.8 s |

A JVM start is about 0.4 s of each. A command that opened and closed the library itself, as an
earlier design did, took 1.2 to 1.8 s, and on an index the app had not filled it showed nothing
(ADR 0001).

## 9. Not done yet

- A `PATH` link for deb and rpm.
- The Windows console launcher.
- `verify`, `sync now`, and OCR commands.

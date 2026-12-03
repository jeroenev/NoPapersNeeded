# ADR 0001: The desktop command line

Status: accepted. How it works now: [docs/CLI_MODE.md](../CLI_MODE.md).

## Context

Scripts and AI agents want to read the library, and sometimes change it, without the window. The
constraints that shape any answer:

- **One process per user on the app's data.** Two processes would open the same index databases
  and drain the same queues, which assume a single process (`SingleInstance`).
- **Opening a library writes to it.** `DeviceIdentity` publishes a probe at every open, and the
  fold may seed or upgrade field definitions. A "read-only" command cannot mean "the process
  writes no byte" without a second way to open a library in `core.app`.
- **Every write already goes through `JournalCoordinator`,** by types; a command that only calls
  the session's facets cannot break that.
- **Every package starts the same launcher with its arguments** (AppImage `AppRun`, the Flatpak's
  `command`, jpackage, `java -jar`).
- A JVM start costs about 0.4 s; opening and closing a library about 0.8 s more.

## Decisions

1. **The app's own launcher is the command line.** `main(args)` with arguments runs the `cli`
   module before any window class loads. No second binary, and it works without a display.
2. **One executor, three hosts, never two processes on one library.** The open app runs a command
   on its own session over a Unix domain socket. While it is closed, the first command that needs
   the library starts the app in the background (`--headless`, no window), which serves the
   commands after it. Only where that cannot run does a command open the library itself, under the
   same lock.
3. **The switch is a device setting** (`cliAccess` in `settings.properties`): not the journal,
   which would turn it on on every device; not `device.db`, which the command would have to open to
   learn whether it may open it. More access asks for the PIN while the app lock is on.
4. **Read-only by types.** A read command gets `LibraryReads`, which has no writing member; only
   the gate makes a `LibraryWrites`, only in read-write mode. Read-only does not cover the open
   itself (no read-only open mode in `core`).
5. **Only reversible writes, over explicit documents.** No delete for good, bake in place, tag or
   field administration, library settings, or AI. No prompts (a pipe would hang): `--dry-run`,
   which needs only read access, and `--yes` above 25 documents.
6. **English output, `--json` versioned.** The Settings UI is in all six locales.
7. **Clikt** (`clikt-core`) parses; the skill is generated from the same command tree.
8. **The app in the background does only the app's local work.** It rescans, watches the folder
   and runs OCR with the local engine. Cloud sync, the mail check and every AI call nobody asked
   for here (automatic vision OCR, enrichment, queued edit runs) wait for the app the user opens: a
   `list` must not reach the user's mailbox or spend on their AI budget. The hold reuses the
   paused state of a reached spending limit (`UnattendedAiPolicy`), so the queues keep their work.
9. **Processes coordinate through two locks, never by polling one alone.** `instance.lock` names
   its holder and is cleared on release and at exit; `start.lock` is held by whoever starts the app
   in the background, and by the app while it takes the library, so a handover's free moment is
   never taken by a new background process. Only a command holding `start.lock` claims the library
   for a moment to see it is free. All of them read the lock by one rule (`LockWatch`); the app
   decides by `AppStart`, and a command by `ReachRule`, a pure function of what each look found,
   which the tests run too. Each process opens each lock file once (`LockFiles`), as
   closing a second descriptor on Linux drops the process's lock.
10. **A command starts on the host's word.** The host waits for the library, then sends
    `ACCEPTED`; a connection that ends before it ran nothing, so the client asks again, and one that
    ends after it fails the command, which is never run twice.

## Considered and not chosen

- **A command that reads `index.db` beside the running app.** A schema bump drops the index, and
  it would read tables that never leave `core`.
- **Only while the app runs.** Useless from cron or over ssh.
- **Every command opens the library itself.** Simplest, and kept where no launcher is known. But each
  command pays about 0.8 s more (20 agent calls: 25 s instead of 8 s), and on an index the app has
  not filled (first use, an index dropped after an update) it lists nothing, since only the app's
  rescan and OCR fill the index from the folder.
- **The background process opens a window when the app starts,** instead of handing the library
  over. That would turn a process started from a terminal (its display, its session, its
  environment) into the user's window.
- **Asking the socket who holds the library.** Once `start.lock` keeps starts apart and the holder's
  name is cleared on release, a name is read only after a failed claim, from a holder that wrote it;
  a host that answers on the socket runs the command anyway.

## Consequences

- The Flatpak starts the app in the background as every package does: a process the command starts
  in a session of its own outlives the command's sandbox (checked on a Flatpak build, with the
  command's `bwrap` gone).
- A document imported while the app is closed is read by the local OCR engine even where the user
  set vision OCR to run automatically; its enrichment waits in the queue for the app.
- A command can hold the library for as long as it runs (a large import); the app waits for it,
  and says so.
- The command-line protocol changes with the app; a client and a running app of different builds
  say "restart the app".

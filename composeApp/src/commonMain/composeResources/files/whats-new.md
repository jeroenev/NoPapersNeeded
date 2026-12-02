# What's new in 0.1.0

## Command line (desktop)

- Scripts and AI agents can now search, read and export your documents from a terminal. It is off until you turn it on in Settings > Security > Command line, and read-only unless you also allow changes there.
- With changes allowed, it can import, tag, fill in, rename, move and trash documents. Nothing it does deletes a document for good.
- `no-papers-needed skill` prints a guide that teaches an AI agent to use it.
- With the app closed, a command starts it in the background, without a window, so the commands after it are quick. It quits after five minutes without a command, or when you open the app. In the background it does not sync, check your email or use AI; those wait until you open the app.

## Report a problem

- Settings > About now has **Report a problem**. It writes a diagnostics file with the app version, platform, library counts and recent log, with document names, paths, addresses and keys removed.
- It opens a prefilled GitHub issue and shows the file's path, so you can attach it in one step.
- Nothing is uploaded automatically. You choose what to share.

## Better crash reports

- Warnings and errors are now kept in a size-capped log file on both desktop and Android, so a crash leaves something to read.
- An uncaught crash is written to that log before the app closes.

## Release notes in the app

- **What's new** is available from Settings > About, and appears once after the app updates.

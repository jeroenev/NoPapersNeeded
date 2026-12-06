# What's new in 0.2.0

## Email import (desktop)

- Settings > Email import can import attachments from one IMAP mailbox while the app is open. The password stays in your system keyring, never in the library.
- Choose where to start: new mail only, the last year, or everything in the folder. Progress and problems show in Settings and Activity.
- A document you deleted stays deleted, and one already in the library is not added twice.

## E-invoices

- A PDF that carries a structured e-invoice (Factur-X, ZUGFeRD, XRechnung or UBL) fills in its invoice fields on import. Invoice data that arrives by email waits in Activity for you to review it.

## Reminders

- Pick a date field in Settings > Documents, and **Upcoming** lists the documents due soon, with a notification when one is due.
- Mark a reminder done from the list or the notification.

## Inbox triage

- Go through the Inbox one document at a time: fill in the fields, then **Mark reviewed & next** (Ctrl+Enter). Undo takes the review and its tags back.

## Command palette

- Ctrl+K searches documents, tags, saved views, settings and actions from anywhere in the app.

## App lock

- Settings > Security can ask for a PIN when the app opens and after a while in the background. On Android you can also unlock with biometrics or the screen lock. Ctrl+Shift+L locks at once.

## Printing

- Print a document from its menu, on desktop and Android.

## Sync and devices

- **Sync health** says whether everything is in sync and what is still waiting, and **Verify library** checks the library against its journal.
- Settings > Devices lists the devices that share the library. Retire one you no longer use, so the trash does not wait for it.
- A trashed document stays in the trash past its retention until every active device has caught up, so none of them loses it.

## AI spend

- Settings > AI shows what each kind of AI work cost, priced from current model prices.
- Automatic AI work pauses when the library's spend over the last 30 days reaches the limit you set, and each run has a cap on its requests.

## Easier to use

- **Reduce motion** in Settings > Appearance skips page and list transitions.
- On a phone, swipe between documents, and pull up a sheet with a document's details.
- Messages show one at a time as they come.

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

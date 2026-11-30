# AGENTS.md

Kotlin/Compose Multiplatform paperless document manager (Android + Linux desktop).
README is the end-user promo page; keep technical detail out of it. DEVELOPMENT.md covers the
design, build/packaging/release details, and the library folder layout.

## Modules

- `core` — platform-agnostic domain: journal, index, fs, pdf, ocr, xmp, Room db.
  Room 3 via KSP, two databases per library: the index (`NpnDatabase`, `index.db`) and the
  device's own state (`DeviceDatabase`, `device.db`); schemas in `core/schemas/<database>/`.
- `core-testing` — fakes of `core`'s facets shared by the commonTest of `core` and `composeApp`
  (`dev.npn.core.testing`). Only test source sets depend on it; a fake both suites need
  goes here rather than into either module's tests.
- `composeApp` — shared Compose UI + viewmodels (`dev.npn.app.ui.*`, `di`, and `platform` for the
  `expect` hooks each platform answers).
- `androidApp` — Android entrypoint (Kotlin package and namespace `dev.npn`, launcher
  `io.github.jeroenev.NoPapersNeeded/dev.npn.MainActivity`). Its applicationId is
  `io.github.jeroenev.NoPapersNeeded`, Play's package name, as `dev.npn` was taken there. The debug
  build is a separate package, `<applicationId>.debug`, so it installs next to the release build.
- `desktopApp` — desktop entrypoint + packaging (deb/rpm/AppImage/uber-jar; Flatpak manifest
  in `desktopApp/flatpak/`, built by `mise package-flatpak`; `mise flathub-manifest` derives the
  Flathub one). The Flatpak app ID is `io.github.jeroenev.NoPapersNeeded`, which Flathub ties
  to the GitHub repo `jeroenev/NoPapersNeeded`; the Android applicationId is the same.
- Java: one JDK, 25 (`jdk` in `libs.versions.toml`), runs Gradle, compiles everything and is the
  desktop runtime. `.java-version` (what the workflows install) and the daemon criteria in
  `gradle/gradle-daemon-jvm.properties` repeat it; `:buildSrc:test` fails when they disagree.
  Bytecode stays at `jvm-target` 17, with `-Xjdk-release` on desktop compilations, because
  Android shares it and minSdk 30 lacks newer library APIs. Raising `jdk` never raises the
  target; raising the target is a separate, Android-driven decision. Compiler warnings are
  errors in every compilation (`npn.toolchain`, and buildSrc's own build); fix the warning, or pass
  `-Pnpn.werror=false` locally while experimenting.
- `buildSrc` — build logic: every task class the build scripts register (packaging, `BuildInfo`,
  `checkLocalization`), and convention plugins that read the catalog: `npn.toolchain` (the JDK and
  bytecode target, applied by every module, plus the SDK levels of `androidApp` and
  `baselineprofile` and every Android module's device-test runner), `npn.kmp-module` (the
  `desktop` and Android library targets and their SDK levels, and the test libraries every
  `commonTest` shares, `core-testing` included, for `core`, `core-testing` and `composeApp`) and
  `npn.detekt` (both detekt runs; the root build applies it to every project,
  and its map of typed compilations is where a new module gets its typed run). Kotlin, the
  Android Gradle plugin and detekt are on buildSrc's classpath, so modules apply them by id, never
  with `alias(...)`: Gradle refuses a version for a plugin that is already there.
- `baselineprofile` — generates androidApp's baseline profile on a device (`mise baseline-profile`);
  never runs in CI. The release build is R8-minified: reflective code or new native/reflection-heavy
  dependencies may need rules in `androidApp/proguard-rules.pro`, and need a check on a device
  with `installBenchmarkRelease` (see DEVELOPMENT.md).
- KMP JVM target is named `desktop` (not `jvm`); source sets are
  `desktopMain`/`desktopTest`, tasks are `:core:desktopTest`, `:composeApp:compileKotlinDesktop`, etc.
- `core` and `composeApp` also run tests against the Android target on a host JVM
  (`withHostTest {}`): `commonTest` compiles for both targets, and `androidHostTest` is where
  tests for `androidMain`-only code go. Anything touching real framework classes needs a device
  test instead — the host JVM has `android.jar` stubs, not an implementation.

## Commands

mise wraps Gradle (`mise tasks` lists all; see `mise.toml` + `.mise/tasks/`). Key ones:

- Tests: `./gradlew :core:desktopTest` and `./gradlew :composeApp:desktopTest`
  (viewmodel tests). `mise test-fast` runs both; `mise test` runs only core. Tests already opt
  in to `ExperimentalCoroutinesApi`.
- Memory: `./gradlew` queues for one of the machine's Gradle build slots (`gradle/build-slot.sh`,
  one per 16 GiB; `NPN_GRADLE_SLOTS` overrides, `0` turns it off), so builds across worktrees and
  agents wait their turn rather than run together. Light builds (spotless, source-only detekt,
  the two guards, `tasks`, `--dry-run`) queue in a separate pool of two, so the pre-commit checks
  never wait behind a test run. A waiting build prints which builds hold the slots: let it wait or
  run it in the background, and never kill another worktree's build to get a slot. Every `:core:desktopTest` run forks up to half the cores' worth of test JVMs (at most
  four unless `-Pnpn.test.forks` says otherwise), each with a 512 MB heap. A build has four
  workers (`org.gradle.workers.max`), the Gradle daemon a 3 GB heap, the Kotlin daemon 2 GB
  (`buildSrc/gradle.properties` repeats its line), and typed detekt runs two tasks at a time
  (`-Pnpn.detekt.typedParallel`); `:buildSrc:test` fails when the two Kotlin daemon lines differ.
  Measurements and the machine-side settings: `docs/DEV_MEMORY.md`. An idle Gradle daemon stops
  after 15 minutes, its Kotlin daemon likewise. Exit 137 is a SIGKILL: check memory pressure and
  the daemons (`./gradlew --status`), then pass a lower `--max-workers`.
- For long builds, simulations and mutation runs, report the command and log path. Check the
  running process and log for progress before restarting. For work spanning sessions, keep
  a checkpoint under `docs/` with completed stages and the next step.
- Same suites on the Android target: `./gradlew :core:testAndroidHostTest
  :composeApp:testAndroidHostTest`. Both are in `check`/`allTests`, so `mise test-all` and
  `mise check` cover them; `mise test-fast` deliberately does not.
- Single test class: `./gradlew :core:desktopTest --tests 'dev.npn.core.journal.OrSetTest'`.
- Library simulation (docs/SIMULATION.md): CI runs a few seeds in its own job.
  Run a long one with `./gradlew --max-workers=8 :core:desktopTest -Pnpn.test.forks=8 --tests
  'dev.npn.core.sim.LibrarySimulationTest*' -Dnpn.sim.seeds=500 -Dnpn.sim.steps=400` (the seeds are
  dealt over eight test classes, which run in up to that many test JVMs at once). Replay a failure
  with `-Dnpn.sim.seed=<seed> -Dnpn.sim.steps=<steps>`, as its message prints.
- Build logic tests (`buildSrc`, e.g. the `checkLocalization` and `checkFieldTypeBranches`
  guards): `./gradlew :buildSrc:test`, and its source-only detekt run, `./gradlew :buildSrc:detekt`
  (the root `detekt` does not reach the included build). Neither is part of `check`; CI runs both
  with the other tests.
- Desktop shell tests (`desktopApp`, e.g. the single-instance lock): `./gradlew :desktopApp:test`.
  CI runs them with the other tests too.
- Live AI endpoint checks are opt-in and skipped by default (they cost money):
  `NPN_LIVE_AI=1 ./gradlew :core:desktopTest --tests 'dev.npn.core.ai.LiveEndpointProbeTest'`.
  Never add a live-endpoint call to a normal test — CI has no credentials.
- Mutation testing (PIT, slow): `./gradlew :core:mutationTest` (`mise mutation`) mutates
  `dev.npn.core.index` and `dev.npn.core.app` against core's desktop tests;
  `-Pnpn.mutation.packages=dev.npn.core.journal` picks others. Report in
  `core/build/reports/pitest/`; how to read a report in `docs/MUTATION_TESTING.md`.
  `-Pnpn.mutation.since=origin/develop` mutates only the core classes a branch changed (feedback,
  not a measurement), `-Pnpn.mutation.classes=<globs>` the classes named. `./gradlew
  :core:compareMutationScore -Pnpn.mutation.baseline=<earlier mutations.xml>` fails when a package's
  score dropped between two runs over the same packages or classes. Never in `check` or `ci.yml`: `mutation.yml` runs it on demand.
- Formatting and lint: `./gradlew spotlessCheck detekt`, then `./gradlew detektTyped` (see
  Detekt below; it compiles first, so keep it a separate invocation from spotless). The pre-commit
  hook runs `spotlessCheck detekt checkLocalization checkFieldTypeBranches` (skipped when the commit
  stages no Kotlin, resources or build configuration); run that set yourself when the hook is not
  installed. The pre-push hook runs the desktop suites of the modules the push changes. A later "apply spotless" or "fix detekt" commit means the earlier
  commit was not ready.
- Android lint: `./gradlew :androidApp:lintDebug` lints the app and, through `checkDependencies`,
  core's and composeApp's Android code. Errors fail it; there is no baseline, and
  `config/lint/lint.xml` is the one configuration.
- Fast UI iteration: `mise hot` (Compose Hot Reload on desktop) opens the real library, so use it
  for development only; for any UI check use `driving-the-desktop-app` instead, and for a still
  the offscreen `ScreenshotCaptureTest` (`refreshing-screenshots`).
  Android-only paths (scanner, share intents, WorkManager) need a device: `mise deploy`. Without a
  phone, `mise emulator --headless [avd]` boots an Android emulator and waits for it; then
  `mise deploy`, `adb exec-out screencap -p > shot.png` to see it, `adb emu kill` to stop it.
  The ML Kit scanner needs a real phone. The APK carries the cloud sync engine (rclone) for
  `arm64-v8a` only: `mise deploy` adds `-Pnpn.rclone.abis=<device abi>` for an x86_64 emulator,
  a bare `installDebug` does not, and cloud sync then fails there. Setup: DEVELOPMENT.md,
  "Android emulator".
- Android builds cross-compile the bundled rclone (cloud sync) into `jniLibs`, so they need
  Go 1.26+ on `PATH` and Android NDK 29 (`sdkmanager --install "ndk;29.0.14206865"`).
  `mise rclone-android` builds just the engine; `-Pnpn.rclone.skip=true` skips it while
  iterating (never for a release). Desktop packaging downloads the pinned rclone release
  (`:desktopApp:downloadRclone`, hash-pinned) into the app image.
- CI (`.github/workflows/ci.yml`) runs these jobs in parallel, `+` joining one Gradle
  invocation's tasks: static (shellcheck of hooks, mise tasks, `.github/scripts` and
  `gradle/build-slot.sh` → actionlint → spotlessCheck + checkLocalization + checkFieldTypeBranches +
  detekt); desktop tests (both desktop suites, without the simulation's seeds, with Kover coverage
  on pushes only (`-Pnpn.coverage=true`) + buildSrc tests and detekt + desktopApp tests →
  committed Room schema exports); simulation (its CI seeds); android (Android-target host tests +
  `compileDeviceTests`, the root task that builds every device test, and so all Android code,
  without a device (add a new module's there) + assembleDebug → Room schema exports); android lint
  (`:androidApp:lintDebug`); typed analysis (`detektTyped`); desktop package (`packageAppImage`).
  The `build` job passes once every other job has: it is the required check, so keep `ci.yml` free
  of a paths filter and keep that job's name. Every workflow that runs Gradle sets it up
  through `.github/actions/setup-build`, whose cache only runs on `develop` write, except
  `release.yml`, which builds without any cache (DEVELOPMENT.md, "Continuous integration"). Mutation testing (`mutation.yml`)
  and the long simulation (`simulation.yml`) run on demand only: never schedule them or make a
  push or release wait on them. Start `gh workflow run simulation.yml` after a change to the
  session, index, journal, file system or sync code, and only then. The other workflows, the
  ruleset and fork approvals: DEVELOPMENT.md, "Continuous integration"; release gating:
  DEVELOPMENT.md, "Releases". A failing run: the `triaging-ci` skill.
- Version: `npn.version` in `gradle.properties` is the only version; everything else derives
  from it (`buildSrc` `NpnVersion`, generated `dev.npn.app.BuildInfo`). Never hardcode a version
  or bump it by hand: `mise release <version>` bumps, commits and tags together, and
  `release.yml` rejects a tag that does not match.
- Verify locally with what the change touches, then let CI run the rest: the pre-commit set, and
  `--tests` for the classes you changed and their neighbours (or one module's suite), one Gradle
  invocation at a time. Don't run `check`, `allTests` or the whole CI task list locally as a matter
  of course: CI runs it in parallel from a warm cache, faster than a local run that shares the
  machine with other worktrees' builds. Run a wider set locally when CI cannot (a device test, the
  long simulation) or when a CI job failed and you are reproducing it.
- A push is not verified until the workflow run on that commit reports; local checks do not stand
  in for the required `build` job. Say which run is still going rather than calling the work done.

## Detekt

- One config, `config/detekt/detekt.yml`, two runs; `check` runs both:
  - `./gradlew detekt`: source-only (no type resolution) over every source set. Fast, needs no
    compile.
  - `./gradlew detektTyped`: the type-resolved per-compilation tasks (`npn.detekt` maps them).
    Only these run the rules that need the Analysis API (`LongParameterList`,
    `UnusedPrivate*`, `UnusedVariable`, `SuspendFunSwallowedCancellation`, ...); the source-only
    run skips them silently. They also load the Compose ruleset (`io.nlopez.compose.rules:detekt`,
    its default config): viewmodels forwarded into child composables, composables without a
    `modifier`, parameter order and naming.
    Device tests, release variants and `baselineprofile` only get the source-only run.
- A rule that exempts tests lists `*testSources` (this build's test source sets) as its
  `excludes`; detekt's own defaults name other builds' source sets and miss `desktopTest` and
  the Android ones.
- No baselines: fix a finding, or suppress a false positive with a one-line reason next to the
  `@Suppress`.
- The typed analysis runs without compiler plugins (kotlinx.serialization, Compose), so it logs
  "compiler errors found during analysis" and can misreport code next to `serializer()` calls or
  `actual` declarations. Suppress a new false positive with a one-line reason that says so;
  don't contort the code around it.
- A complexity `@Suppress` (`LongMethod`, `LongParameterList`, `TooManyFunctions`,
  `CyclomaticComplexMethod`, ...) needs a one-line reason next to it and is called out in the
  PR. Prefer the real fix.
- `LongMethod` ignores `@Composable` functions: their length measures UI-tree depth, not
  complexity.
- `ForbiddenComment` rejects `TODO:`, `FIXME` and `STOPSHIP:`, and `NotImplementedDeclaration` a
  `TODO()` call: track unfinished work as an issue.
- Typed `SuspendFunInFinallySection` (main sources): a `finally` that suspends does its cleanup in
  `withContext(NonCancellable)`, or a cancelled coroutine skips it. Where the enclosing block or the
  callee already is NonCancellable, suppress the hit with that reason.
- The config enables potential-bug rules beyond detekt's defaults and lists the ones tried and
  left off, with why: read it before enabling or disabling a rule.

## Architecture invariants (do not break)

- Library folder is the source of truth; SQLite/Room index is a disposable, rebuildable
  cache stored outside the library folder and never synced. Its builders fall back to a
  destructive migration, and a dropped index rebuilds from the folder on the next open.
- What only this device knows, which nothing could rebuild (journal device id, OCR and AI
  enrichment queues, queued AI edit runs, enrichment marks, assistant chats, the library's cloud
  remote and what the cloud sync knows of it, the operations a crash may cut short), lives in
  `device.db` (`DeviceDatabase`) beside the index: never synced, never dropped, real migrations
  only. `DeviceDatabaseSchemaTest` pins each shipped version's identity hash (append only, never
  edit an entry) and opens every shipped schema through the production builder, and CI fails when
  the compiled schema export differs from `core/schemas`. Library data (settings, saved views,
  rules) belongs in the journal, not in either database.
- PDFs are immutable after import (rename/move only). Sole exception: explicit
  bake-in-place, which replaces only the bytes it read and hashed as the document's (while the
  file keeps the size and mtime it had then) and records a `relink` journal event for the new hash
  and nothing else: the fold shows a relink target its predecessors' metadata as its own
  (`FoldedState.inheritedFields`), so nothing is copied.
- All app-written files in `.npn/` are write-once. Journal transactions are content-addressed
  by their complete-file SHA-256 and require verified create-without-replacement publication;
  OCR sidecars are keyed by hash and writer (device id + engine). Never append to or rewrite a
  published object. New journal writes must go through `JournalCoordinator` (`core.index`) — this is enforced
  at the type level, not just by convention: `ContentAddressedJournalWriter` is `internal` to
  `core` and the coordinator's `writer` is private, so no outside caller can grab a raw writer.
- The journal is written only as storage-v2 objects; compaction snapshots are read, never written;
  a storage-v1 segment is no longer read; the app never deletes a journal object.
  A filesystem that cannot publish without replacement (no hard link, no exclusive rename) refuses to open the library,
  at every open (`DeviceIdentity` publishes before anything is written); never
  add a fallback format. `device.id` belongs to one installation:
  `DeviceIdentity` gives a restored or cloned installation a fresh one (ARCHITECTURE.md,
  "Journal storage").
- Older builds refuse a journal object holding an op they do not know (a new system property or
  field type counts): they block writes and stop opening the library. Avoid new ops; an unavoidable
  one ships in a build that reads it before any build writes it, and its commit says so.
- Document identity = SHA-256 of bytes; duplicates are forbidden (one canonical path per hash).
  A path holds one row: a trashed, deleted or missing row gives it up to a live document, flags
  kept (`DocumentDao.upsertAll`; for a rename or move onto it, `DocumentPathReconciler`). A hidden
  document is back only when the file at its path hashes to it; something else at its old name,
  or a file still being written, is no evidence. An import is a duplicate only of a live document
  whose file holds the bytes (the size and mtime its row stored prove that, as for a rescan; a
  drifted stat means hashing the file); a hidden document's bytes bring it back (`ImportService`),
  since a caller may delete a duplicate's source. Bytes a relink superseded (a bake's original)
  bring nothing back, as no event makes a superseded document live: an import of them is a
  duplicate of the document they became while the library shows it, else refused, and a rescan
  gives a file of them no row. A file is moved, trashed or deleted as a document's only while it
  holds the document's bytes by that same proof (`holdsDocument`) or a hash; another file at the
  document's path is left for the next rescan.
- Merge semantics: OR-set for tags, HLC last-writer-wins for single-value fields, system
  properties, settings and field definitions, and for trash/restore and delete/undelete.
- Document fields are registry data, not code. Title, correspondent, docType, docDate and notes
  are ordinary `field-set` fields whose definitions the library seeds; there is no per-field
  Kotlin. That includes what a model is told: a field's type, its `perDocument` flag (the title's
  value is its own, so no vocabulary is shared and it is written in the app's language) and its
  hint, which carries the seeded fields' guidance. A change to the seeds raises
  `FieldKeys.SEED_VERSION`; `FieldKeys.upgradeSeeded` then brings libraries seeded earlier up to
  it once, never overriding what their users changed. An exhaustive `when (FieldType)` belongs
  only in `FieldValues` (canonical form) and in the UI, where the type picks a control:
  `FieldEditor.kt` (the editor and its type label) and the filter sheet's per-type filter
  control. Every other branch reads the `FieldDef`'s data (its flags and hint, and the
  capabilities each `FieldType` constant must declare, such as `singleLine` or `hasVocabulary`),
  never compares or switches on the type; `./gradlew checkFieldTypeBranches` (in `check`, CI and
  the pre-commit hook) fails on a `FieldType.X ->` branch, an `==`/`!=` against a constant or an
  `is FieldType` in main sources outside those files (`build.gradle.kts` lists them). Storage is always the canonical form; a blank value
  clears the field and is never stored as `""`. Each number has exactly one canonical form (`7`,
  `1.5`), so canonical strings compare as values; the fold reads what older builds stored (`007`,
  `1.50`) through `FieldValues.normalized`. The five typed `documents` columns are a read cache
  the fold writes from the field map, never a second source.

## Agent skills

Repo skills live in `.agents/skills/` (`.claude/skills` links to it). Reach for:

- `driving-the-desktop-app` to click through the real desktop UI (never `mise hot` or
  `:desktopApp:run` against the real home); `refreshing-screenshots` for the README/Play Store
  stills, which its offscreen capture test renders (`NPN_SCREENSHOTS=…`); `testing-on-android`
  for phone or emulator verification; `triaging-ci` for a failing workflow; `standards-review`
  to review a diff against these rules and its issue.
- Issues are GitHub issues (`docs/agents/issue-tracker.md`, triage labels in
  `docs/agents/triage-labels.md`). Domain docs are single-context: `CONTEXT.md`, ADRs in
  `docs/adr/` (`docs/agents/domain.md`).

## Bugs, reviews and done

- A bug found in the session, index, journal or lifecycle code first becomes a generator operation,
  a fault or an invariant in the library simulation (docs/SIMULATION.md). Add an example test only
  when the simulation cannot express the bug.
- Stability over churn in `core.app`, `core.index` and `core.journal`: a change there is a bug fix,
  a new operation, or a refactor the simulation is already green on (a long run,
  `simulation.yml` or locally, over fresh seeds). A rename or restructuring with no behaviour behind
  it waits until then; a review round in those packages reports what the simulation or an
  invariant would have caught, not style.
- A review finding becomes a commit only with a reproducer: a failing test, a simulation operation
  or invariant, or a user-reachable path with steps. A theoretical interleaving without one is a
  proposal or an issue, not a fix to land. Review the diff since a fixed point.
- Before adding complexity for a speculative or vanishingly unlikely race or security edge case,
  explain the concrete failure mode, likelihood, and complexity cost to the user and get their
  buy-in.
- Done is measured, not reviewed: the long simulation run passes with `KnownIssues` empty, and the
  mutation score of `core.index`/`core.app`/`core.journal` (Commands, "Mutation testing") does not
  drop against the last run's `mutations.xml` (`compareMutationScore`; `mutation.yml` compares with
  the last successful full run on `develop`, else on `main`, in the run's summary). Another review round, of the diff or the whole
  codebase, is not a stopping criterion.

## Conventions

- Read ARCHITECTURE.md for the module/package map, data flow, and where to look
  for common tasks before navigating the codebase.
- CONTEXT.md is the domain glossary: what terms such as Field, Edit Run or Review mean here.
- Commit messages: `[main] Imperative summary` (branch name in brackets).
- In a shared checkout, inspect the staged diff and stage only your hunks. Keep branches to one
  concern, rebase your branch on main, and merge with `--ff-only`. Preserve other agents' work
  and branches. Ask before changing Git configuration or hooks.
- Shared Flow subscriptions use `WhileSubscribedTimeout` (`WhileSubscribed(5_000)`, in
  `composeApp`'s `ui/common/StateFlowConfig.kt`) instead of inline timeouts; typed detekt forbids
  `SharingStarted.WhileSubscribed` elsewhere.
- Wall-clock time comes from an injected `EpochClock` (`SystemEpochClock` in production); outside
  tests, typed detekt forbids `System.currentTimeMillis`, `Instant.now` and `Clock.System.now`.
- Use `material-icons-extended` for semantically correct icons (already a dependency).
- Around suspend code use `runCatchingCancellable` (`core.util`), never `runCatching` or a bare
  `catch (Throwable)`: cancellation must propagate, not be recorded as a failure. Typed detekt's
  `SuspendFunSwallowedCancellation` enforces it. Error text is `Throwable.reason()`.
- Background work nobody awaits reports failures through `NpnLog` (`SessionDeps.log`) with
  `log.runLogged("what") { … }`, never `println` or a silent `runCatching`. User data in a log
  message (a document's name or path, a tag, a folder, a title) goes in as
  `sensitive(value, DOCUMENT)` (`core.util`), which logs a placeholder: the log reaches the
  diagnostics bundle. `LogMessageUserDataTest` fails on the usual names logged raw. Outside tests, typed
  detekt forbids `print`/`println`, `runBlocking`, `Thread.sleep` (`ForbiddenMethodCall`) and
  `GlobalScope` (`GlobalCoroutineUsage`).
- A viewmodel reports to the user through `MessagesViewModel`: `message(text, action)`, and every
  write through `launchReporting(failed)` (or `reporting` inside a coroutine it launched), where
  `failed` is the whole failure sentence with the reason as `%1$s`. A write over many items goes
  through `forEachReporting` with a `BulkFailure` (the reason when one failed, the count when
  several did), or `countReporting` for a core call that counts its own failures. Never raise a
  snackbar from a composable. New text is `UiText.Res`/`UiText.Plural` over a whole-sentence
  resource in all six locales, never a sentence stitched from fragments; `UiText.Raw` is only for
  untranslated text such as a file name or an exception's message. Viewmodel tests assert on the
  `UiText` itself.
- UI is built from the shared pieces in `ui/common` (`SettingsSection`, `SwitchRow`, `HelpText`,
  `Dropdown`, `ExpanderRow`, `SuggestField`, `BackTopBar`, `TooltipIconButton`, ...) rather than a
  screen's own copy, and a screen binds keys only through `keyShortcuts`/`previewKeyShortcuts`.
  Leaf composables take state and an actions interface, never a viewmodel; wide-or-compact comes
  from `LocalWindowWidthClass`, never a screen's own window-width check.
- Facets follow the contract in ARCHITECTURE.md: main-safe, expected failures as a typed outcome
  with an error enum (mapped to a string resource in `composeApp`, never English from `core`),
  throws only for bugs and misuse. The one exception, by design: the AI endpoint's failures
  (`AiChat.ask`, `AiSuggest.suggestEdits`, `AiModelCatalog`) throw, and the UI shows the server's
  text. Don't wrap them in an outcome, and don't copy that elsewhere.
- JSON goes through `NpnJson.Persisted` (what the app writes and reads back) or `NpnJson.Lenient`
  (model output, third-party responses), never a new `Json {}`. Only `JournalCodec` keeps its own;
  typed detekt forbids the `Json {}` builder everywhere else.

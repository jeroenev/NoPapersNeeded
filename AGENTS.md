# AGENTS.md

Kotlin/Compose Multiplatform paperless document manager (Android + Linux desktop).
README is the end-user promo page; keep technical detail out of it. DEVELOPMENT.md covers the
design, build/packaging/release details, CI and the library folder layout; ARCHITECTURE.md the
module/package map and data flow; CONTEXT.md the domain glossary.

## Modules

- `core` — platform-agnostic domain: journal, index, fs, pdf, ocr, xmp, Room db.
  Room 3 via KSP, two databases per library: the index (`NpnDatabase`, `index.db`) and the
  device's own state (`DeviceDatabase`, `device.db`); schemas in `core/schemas/<database>/`.
- `core-testing` — fakes of `core`'s facets shared by the commonTest of `core` and `composeApp`
  (`dev.npn.core.testing`). Only test source sets depend on it; a fake both suites need
  goes here rather than into either module's tests.
- `composeApp` — shared Compose UI + viewmodels (`dev.npn.app.ui.*`, `di`, and `platform` for the
  `expect` hooks each platform answers).
- `androidApp` — Android entrypoint (package `dev.npn`, applicationId
  `io.github.jeroenev.NoPapersNeeded`; the debug build is `<applicationId>.debug` and installs
  beside the release build). The release build is R8-minified: reflective code or
  native/reflection-heavy dependencies may need rules in `androidApp/proguard-rules.pro` and a
  device check with `installBenchmarkRelease` (DEVELOPMENT.md).
- `cli` — the desktop command line (`dev.npn.cli`, over `core` alone; docs/CLI_MODE.md, why in
  docs/adr/0001-command-line.md). A command never opens the library itself: it runs in the open app
  or the app in the background (`--headless`), over the socket. Read commands get `LibraryReads`;
  only the gate hands out `LibraryWrites`, in read-write mode; only `SessionLibrary.kt`,
  `AppCommandLine.kt` and `Headless.kt` see a `LibrarySession` (`CommandBoundaryTest`). A change to
  a command changes the committed `cli/src/test/resources/skill/SKILL.md`
  (`NPN_SKILL_GOLDEN=1 ./gradlew :cli:test --tests '*SkillTest'`).
- `desktopApp` — desktop entrypoint + packaging (deb/rpm/AppImage/uber-jar, Flatpak
  `io.github.jeroenev.NoPapersNeeded` in `desktopApp/flatpak/`).
- `baselineprofile` — generates androidApp's baseline profile on a device
  (`mise baseline-profile`); never runs in CI.
- `buildSrc` — every task class the build scripts register, and the convention plugins that read
  the catalog: `npn.toolchain` (JDK, bytecode target, Android SDK levels and device-test runner;
  every module), `npn.kmp-module` (the `desktop` and Android library targets and shared
  `commonTest` libraries, for `core`, `core-testing`, `composeApp`) and `npn.detekt` (both detekt
  runs; its map of typed compilations is where a new module gets its typed run). Kotlin, AGP and
  detekt are on buildSrc's classpath: modules apply them by id, never with `alias(...)`.
- KMP JVM target is named `desktop` (not `jvm`): `desktopMain`/`desktopTest`,
  `:core:desktopTest`, `:composeApp:compileKotlinDesktop`. `core` and `composeApp` also run their
  tests on the Android target on a host JVM (`withHostTest {}`): `commonTest` compiles for both,
  `androidHostTest` holds tests for `androidMain`-only code, and anything touching real framework
  classes needs a device test (the host JVM has `android.jar` stubs only).
- Java: one JDK, 25 (`jdk` in `libs.versions.toml`); `.java-version` and
  `gradle/gradle-daemon-jvm.properties` repeat it and `:buildSrc:test` fails when they disagree.
  Bytecode stays at `jvm-target` 17 (Android's minSdk 30 decides it; raising `jdk` never raises
  it). Compiler warnings are errors everywhere; fix the warning, or pass `-Pnpn.werror=false`
  locally while experimenting.

## Commands

mise wraps Gradle (`mise tasks` lists all).

- Tests: `./gradlew :core:desktopTest` and `./gradlew :composeApp:desktopTest` (`mise test-fast`
  runs both; `mise test` only core). Single class:
  `./gradlew :core:desktopTest --tests 'dev.npn.core.journal.OrSetTest'`. Android-target host
  tests: `./gradlew :core:testAndroidHostTest :composeApp:testAndroidHostTest` (in
  `check`/`mise test-all`, not in `test-fast`). Tests already opt in to `ExperimentalCoroutinesApi`.
- Other suites, all run by CI but not by `check`: `./gradlew :buildSrc:test :buildSrc:detekt`
  (build logic; the root `detekt` does not reach the included build),
  `./gradlew :desktopApp:test` (desktop shell) and `./gradlew :cli:test` (the command line).
- Formatting and lint: `./gradlew spotlessCheck detekt checkLocalization checkFieldTypeBranches`
  (the pre-commit set; run it yourself when the hook is not installed), then, as a separate
  invocation, `./gradlew detektTyped`. Android lint: `./gradlew :androidApp:lintDebug` (no
  baseline; `config/lint/lint.xml`). A later "apply spotless" or "fix detekt" commit means the
  earlier commit was not ready.
- Library simulation (docs/SIMULATION.md), long run: `./gradlew --max-workers=8
  :core:desktopTest -Pnpn.test.forks=8 --tests 'dev.npn.core.sim.LibrarySimulationTest*'
  -Dnpn.sim.seeds=300 -Dnpn.sim.steps=400 -Dnpn.sim.firstSeed=<fresh>`, on an otherwise idle
  machine (contention halves its speed; a fork count must divide 8). Replay a failure with
  `-Dnpn.sim.seed=<seed> -Dnpn.sim.steps=<steps>`, as its message prints.
- Mutation testing (PIT, slow): a full run goes to GitHub, never to the laptop
  (`gh workflow run mutation.yml --ref <branch>`; `-f since=origin/develop` for a branch's classes
  only). Locally, only a few named classes: `mise mutation 'dev.npn.core.index.Indexer*'`
  (`:core:mutationTest -Pnpn.mutation.classes=…`), before and after a change, with
  `:core:compareMutationScore -Pnpn.mutation.baseline=<mutations.xml>`. Reading a report:
  docs/MUTATION_TESTING.md.
- Live AI endpoint checks cost money and are opt-in:
  `NPN_LIVE_AI=1 ./gradlew :core:desktopTest --tests 'dev.npn.core.ai.LiveEndpointProbeTest'`.
  Never add a live-endpoint call to a normal test: CI has no credentials.
- UI: `driving-the-desktop-app` for any UI check, `refreshing-screenshots` for stills. `mise hot`
  opens the real library: development only. Android-only paths need a device or emulator: the
  `testing-on-android` skill (`mise deploy`, `mise emulator --headless`).
- Android builds cross-compile the bundled rclone, so they need Go 1.26+ and NDK 29
  (DEVELOPMENT.md); `-Pnpn.rclone.skip=true` skips it while iterating, never for a release.
- Linux packages run the app once, on Xvfb and a copy of the demo library, to record the AOT cache
  they ship (`trainAotCache`; DEVELOPMENT.md, "The AOT cache"); `-Pnpn.aot.skip=true` leaves it out
  while iterating, never for a release. A JVM option added to the launcher, or a packaging step that
  changes a jar or its file time, can make the JVM refuse the cache without a word:
  `.github/scripts/check-aot-cache.sh` checks the built packages.
- Version: `npn.version` in `gradle.properties` is the only version. Never hardcode or bump it by
  hand: `mise release <version>` bumps, commits and tags together.
- Memory: `./gradlew` queues for a machine-wide build slot (`gradle/build-slot.sh`), so builds
  across worktrees wait their turn. Let a waiting build wait or run it in the background; never
  kill another worktree's build. Exit 137 is a SIGKILL: check `./gradlew --status` and pass a
  lower `--max-workers`. Sizes and tuning: docs/DEV_MEMORY.md.
- Long builds, simulations and mutation runs: report the command and log path, and check the
  running process and log before restarting. Work spanning sessions keeps a checkpoint under
  `docs/` with completed stages and the next step.

## Verification and CI

- Verify locally with what the change touches: the pre-commit set, and `--tests` for the classes
  you changed and their neighbours (or one module's suite), one Gradle invocation at a time. Don't
  run `check`, `allTests` or the whole CI task list locally as a matter of course; do run wider
  sets CI cannot (a device test, the long simulation) or to reproduce a failed CI job
  (`triaging-ci` skill).
- A push is not verified until the CI run on that commit reports; local checks do not stand in
  for the required `build` job. Say which run is still going rather than calling the work done.
- `ci.yml`: keep it free of a paths filter and keep the `build` job's name (the ruleset requires
  it). A new module's device tests go into the root `compileDeviceTests` task. Every Gradle
  workflow sets up through `.github/actions/setup-build`. Job breakdown and caching: DEVELOPMENT.md,
  "Continuous integration".
- `mutation.yml` and `simulation.yml` run on demand only: never schedule them or make a push or
  release wait on them. Start `gh workflow run simulation.yml` once per branch that changes the
  session, index, journal, file system or sync code, on its last commit there, and only then; a
  later commit there needs another run. Never start a mutation run on `develop` for a baseline: a
  branch's full run finds, waits for or starts its base commit's. While iterating on a finding,
  replay its seed or run a targeted test, never the long run.

## Detekt

- One config, `config/detekt/detekt.yml`, two runs; `check` runs both:
  - `./gradlew detekt`: source-only over every source set. Fast, needs no compile.
  - `./gradlew detektTyped`: the type-resolved per-compilation tasks. Only these run the rules
    that need the Analysis API (`LongParameterList`, `UnusedPrivate*`, `UnusedVariable`,
    `SuspendFunSwallowedCancellation`, ...) and the Compose ruleset (missing `modifier`,
    parameter order and naming). Device tests, release
    variants and `baselineprofile` only get the source-only run.
- A rule that exempts tests lists `*testSources` as its `excludes`; detekt's defaults miss
  `desktopTest` and the Android source sets.
- No baselines: fix a finding, or suppress a false positive with a one-line reason next to the
  `@Suppress`.
- The typed analysis runs without compiler plugins (serialization, Compose), so it can misreport
  code next to `serializer()` calls or `actual` declarations. Suppress such a false positive with
  a reason that says so; don't contort the code around it.
- A complexity `@Suppress` (`LongMethod`, `LongParameterList`, `TooManyFunctions`,
  `CyclomaticComplexMethod`, ...) needs a reason and is called out in the PR. Prefer the real
  fix. `LongMethod` ignores `@Composable` functions.
- `ForbiddenComment` rejects `TODO:`, `FIXME`, `STOPSHIP:`, and `NotImplementedDeclaration` a
  `TODO()` call: track unfinished work as an issue.
- Typed `SuspendFunInFinallySection`: a suspending `finally` does its cleanup in
  `withContext(NonCancellable)`; where it already runs NonCancellable, suppress with that reason.
- The config lists the potential-bug rules tried and left off, with why: read it before enabling
  or disabling a rule.

## Architecture invariants (do not break)

Details and the code that enforces each: ARCHITECTURE.md.

- Library folder is the source of truth; the SQLite/Room index is a disposable, rebuildable cache
  outside the library folder, never synced. Its builders fall back to a destructive migration.
- What only this device knows and nothing could rebuild (journal device id, OCR/AI enrichment
  queues, queued edit runs, enrichment marks, assistant chats, the cloud remote and its sync
  state, interrupted operations) lives in `device.db`: never synced, never dropped, real
  migrations only. `DeviceDatabaseSchemaTest` pins each shipped version's identity hash (append
  only); CI fails when the schema export differs from `core/schemas`. Library data (settings,
  saved views, rules) belongs in the journal, not in either database.
- PDFs are immutable after import (rename/move only). Sole exception: explicit bake-in-place,
  which replaces only the bytes it read and hashed (while the file keeps that size and mtime) and
  records a `relink` event for the new hash; the fold shows the relink target its predecessors'
  metadata (`FoldedState.inheritedFields`).
- All app-written files in `.npn/` are write-once. Journal transactions are content-addressed by
  SHA-256 and published create-without-replacement; OCR sidecars are keyed by hash and writer.
  New journal writes go through `JournalCoordinator` (`core.index`), enforced by visibility.
- The journal is written only as storage-v2 objects; compaction snapshots are read, never
  written; storage-v1 is no longer read; the app never deletes a journal object. A filesystem
  that cannot publish without replacement refuses to open the library; never add a fallback
  format. `device.id` belongs to one installation (`DeviceIdentity` re-keys a clone).
- Older builds refuse a journal object holding an op they do not know (a new system property or
  field type counts). Avoid new ops; an unavoidable one ships in a build that reads it before any
  build writes it, and its commit says so.
- Document identity = SHA-256 of bytes; one canonical path per hash, and a path holds one row.
  A file counts as a document's (to move, trash, delete, revive or dedupe against) only when it is
  proven to hold its bytes: a stored size+mtime match or a hash (`holdsDocument`). Hidden,
  superseded and path-collision cases: ARCHITECTURE.md (`ImportService`,
  `DocumentPathReconciler`, `DocumentDao.upsertAll`).
- Merge semantics: OR-set for tags; HLC last-writer-wins for single-value fields, system
  properties, settings, field definitions, trash/restore and delete/undelete.
- Document fields are registry data, not code: title, correspondent, docType, docDate and notes
  are seeded `field-set` fields, and what a model is told comes from the `FieldDef` (type,
  `perDocument`, hint). A seed change raises `FieldKeys.SEED_VERSION`. An exhaustive
  `when (FieldType)` belongs only in `FieldValues` and the UI's type-picks-a-control files;
  everywhere else reads `FieldDef`/`FieldType` capabilities, and `checkFieldTypeBranches`
  enforces it. Storage is always the canonical form; a blank value clears the field. The typed
  `documents` columns are a read cache the fold writes.

## Bugs, reviews and done

- A bug found in the session, index, journal or lifecycle code first becomes a generator
  operation, a fault or an invariant in the library simulation. Add an example test only when the
  simulation cannot express it.
- Stability over churn in `core.app`, `core.index` and `core.journal`: bugs there show up in
  interleavings and crashes that review and unit tests miss, so the library simulation is the
  check. A refactor there is welcome when it makes the code easier to reason about, and lands under
  these conditions:
  - it sits on its own branch, with no behaviour change mixed in;
  - a long simulation run on fresh seeds passes on the base before you start, and again on the
    branch;
  - the mutation score of those packages doesn't drop.

  A review round there reports what the simulation or an invariant would have caught, not style.
- A review finding becomes a commit only with a reproducer: a failing test, a simulation operation
  or invariant, or a user-reachable path with steps; otherwise it is an issue. Review the diff
  since a fixed point.
- Before adding complexity for a speculative race or security edge case, explain the failure
  mode, likelihood and cost to the user and get their buy-in.
- Done is measured, not reviewed: 300 fresh seeds of 400 steps (`simulation.yml`'s defaults, a
  green summary job) pass once on the branch's last commit that touches the session, index,
  journal, file system or sync code, with `KnownIssues` empty. That is a sample, not a proof: it
  misses a bug one seed in 100 reaches 5% of the time (docs/SIMULATION_SPEED.md). Another review
  round is not a stopping criterion.
- Mutation testing depends on what the branch changes. `core.index`, `core.app` or `core.journal`
  (main code or their tests): a full `mutation.yml` run on its last such commit is green, so their
  score has no confirmed drop against the commit the branch left `develop` at. Other main code in
  `core`: a `since=origin/develop` run, whose survivors you read; a test weakened outside the
  changed classes then shows up only in a later full run, which is accepted. Neither: no run. A
  red run that says NOT COMPARED measured nothing: re-run its failed jobs.

## Agent skills and issues

Repo skills live in `.agents/skills/` (`.claude/skills` links to it): `driving-the-desktop-app`,
`refreshing-screenshots`, `testing-on-android`, `triaging-ci`, `standards-review`. Issues are
GitHub issues (`docs/agents/issue-tracker.md`, labels in `docs/agents/triage-labels.md`). ADRs go
in `docs/adr/` (`docs/agents/domain.md`).

## Conventions

- Read ARCHITECTURE.md before navigating the codebase.
- `develop` is the integration branch: branch from it, target pull requests at it. `main` is the
  release branch (DEVELOPMENT.md, "Releases").
- Commit messages: `[fix/foo] Imperative summary` (the branch name in brackets).
- Opening a pull request: push the feature branch first (`git push -u origin <branch>`, which runs the
  pre-push hook), then call `pull_request_create`; a branch that tool still has to push waits on the
  user's approval. Never `--no-verify`, and never push `main` or `develop` this way.
- In a shared checkout, inspect the staged diff and stage only your hunks. Keep branches to one
  concern, rebase on `develop`, and merge with `--ff-only`. Preserve other agents' work and
  branches. Ask before changing Git configuration or hooks.
- Shared Flow subscriptions use `WhileSubscribedTimeout` (`ui/common/StateFlowConfig.kt`), never
  an inline `SharingStarted.WhileSubscribed`.
- Wall-clock time comes from an injected `EpochClock`; never `System.currentTimeMillis`,
  `Instant.now` or `Clock.System.now` outside tests.
- Icons are `dev.npn.app.ui.icons.Icons`, copies of the Material icons in use under Compose's own
  names (`Icons.Outlined.Folder`). Pick the one with the right meaning from the full Material set,
  import it (`dev.npn.app.ui.icons.outlined.Folder`) and run `mise material-icons`, which rewrites
  the generated files from the imports. Never edit those, or depend on `material-icons-extended`.
- Around suspend code use `runCatchingCancellable` (`core.util`), never `runCatching` or a bare
  `catch (Throwable)`. Error text is `Throwable.reason()`.
- Background work nobody awaits reports failures through `NpnLog` with `log.runLogged("what")`.
  User data in a log message goes in as `sensitive(value, DOCUMENT)`: logs reach the diagnostics
  bundle (`LogMessageUserDataTest`). Never `print`/`println`, `runBlocking`, `Thread.sleep` or
  `GlobalScope` outside tests.
- A viewmodel reports to the user through `MessagesViewModel`: `message(text, action)`, and every
  write through `launchReporting(failed)` (or `reporting`), where `failed` is the whole failure
  sentence with the reason as `%1$s`. Writes over many items use `forEachReporting` with a
  `BulkFailure`, or `countReporting`. Never raise a snackbar from a composable. New text is
  `UiText.Res`/`UiText.Plural` over a whole-sentence resource in all six locales; `UiText.Raw`
  only for untranslated text. Viewmodel tests assert on the `UiText`.
- UI is built from the shared pieces in `ui/common` (`SettingsSection`, `SwitchRow`, `HelpText`,
  `Dropdown`, `ExpanderRow`, `SuggestField`, `BackTopBar`, `TooltipIconButton`, ...); keys bind
  only through `keyShortcuts`/`previewKeyShortcuts`. A screen may hand its viewmodel to the
  composables it is built from; a leaf composable that several viewmodels share, or that a test
  renders on its own, takes state and an actions interface. A composable gets its viewmodel as a
  parameter's default (`vm: X = viewModel { … }`); building one in the body, for a starting state
  no default can give, takes a `ViewModelInjection` suppression saying so. Wide-or-compact comes
  from `LocalWindowWidthClass`.
- Facets follow ARCHITECTURE.md's contract: main-safe, expected failures as a typed outcome with an
  error enum (mapped to a string resource in `composeApp`, never English from `core`), throws only
  for bugs and misuse. Sole exception: the AI endpoint's failures (`AiChat.ask`,
  `AiSuggest.suggestEdits`, `AiModelCatalog`) throw and the UI shows the server's text; don't
  wrap them, and don't copy that elsewhere.
- JSON goes through `NpnJson.Persisted` or `NpnJson.Lenient`, never a new `Json {}` (only
  `JournalCodec` keeps its own).

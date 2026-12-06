# Simplification & Refactoring Plan

**Goal:** make the repo smaller, simpler and easier to maintain, with bold structural refactors where
they pay off, and without giving up any feature or any reliability.

**Line count is the scoreboard, not the target.** A change belongs here when it removes a concept, a
layer or a duplicate. A change that only moves the same code onto fewer lines (joined parameter
lists, stripped comments, merged files) does not, and none of those are counted below.

Time is not a constraint: every gate below may be as slow as it needs to be (full PIT runs, long
simulations, device checks).

---

## Start here (handoff)

This file is written to be picked up by an agent with no other context. Read it whole, then
AGENTS.md and ARCHITECTURE.md, before touching code.

- **Where things stand:** section 13 is the checkpoint, with the next step at its top; update it
  after every sub-phase.
- **One branch.** The owner asked for the whole plan on one branch, `feature/major-refactor`, cut
  from `develop` at `dd8a4e90`. Sub-phases are separate commits on it (worked in delegate worktrees
  and brought in with `git cherry-pick`), so a regression still bisects to one step. Pushed to `origin` for
  review; rebased onto `origin/develop` before the merge.
- **Order:** Phase 1 first, always. Phases 2 to 5 are independent of each other and may run in any
  order or in parallel on separate branches; the suggested order is 1, 2, 3, 4, 5. Phase 6 runs
  last for a module, after that module's main code has settled, since refactors move tests.
- **Commits:** `[feature/major-refactor] Imperative summary`, one concern per commit.
- **How every step runs:** measure, spike on the smallest real case, compare the spike with the
  estimate, then do the rest or drop the step and record why in section 13. A step that does not
  make the code simpler is dropped, whatever lines it saves.
- **What is verified and what is not.** Every file, count and rule named here was checked on
  `dd8a4e90`. The *diagnoses* in Phases 3.3 to 3.5 and in Phase 5's `core.mail`, `core.sync` and
  `aiedit` items (that layers overlap or plumbing is duplicated) come from the first draft's survey
  and were not confirmed line by line: treat each as a hypothesis its spike has to confirm.
- **Ask the owner before:** committing or pushing; reducing the AI tool surface; removing a
  feature; a paid live AI run; anything section 10 lists as left alone; changing Git hooks or
  configuration.

### Measuring

Lines are counted over tracked `.kt` files; a file is "test" when its path contains `test`
(any case), otherwise "main". This reproduces section 1:

```bash
for m in core core-testing composeApp androidApp desktopApp cli buildSrc baselineprofile; do
  main=$(git ls-files "$m/*.kt" | grep -vi test | xargs -r cat | wc -l)
  test=$(git ls-files "$m/*.kt" | grep -i test | xargs -r cat | wc -l)
  echo "$m main=$main test=$test"
done
```

---

## 0. State of this plan

- **Worktree repaired (2026-12-04).** The files match `origin/develop` at `dd8a4e90`; this file is
  the only addition.
- **Checked against develop at `dd8a4e90`.** Every file, count and rule named below was looked up
  on that commit. Re-check a phase's numbers when it starts if develop has moved on.
- **What develop added since the first draft (93 commits, `b6df1d2e..dd8a4e90`), and where it lands
  here:**
  - the `cli` module, 5.5k lines main and 3.5k test: Phase 5 ("One read path") and Phase 6;
  - about 3k lines of `core` tests, nearly all from `fix/*` branches pinning a named bug, plus four
    simulation-side harness tests: these fall under Phase 6's "pins a past bug" rule and stay;
  - about 1k lines net in `core` main (bug fixes in sync, bake, trash, the verifier) and 400 in
    `composeApp` (the command line's settings): no new target of their own.

---

## 1. Baseline (develop at `dd8a4e90`)

| Module | Main files | Main lines | Test files | Test lines |
|---|---:|---:|---:|---:|
| `core` | 300 | 48,736 | 360 | 64,690 |
| `composeApp` | 251 | 44,931 | 181 | 28,666 |
| `cli` | 20 | 5,528 | 14 | 3,562 |
| `buildSrc` | 20 | 1,738 | 15 | 1,241 |
| `androidApp` | 6 | 970 | 1 | 107 |
| `desktopApp` | 4 | 522 | 3 | 140 |
| `core-testing` | 0 | 0 | 7 | 580 |
| `baselineprofile` | 1 | 128 | 0 | 0 |
| **Total `.kt`** | **602** | **102,553** | **581** | **98,986** |

**201,539 lines of Kotlin.** Two findings shape the plan:

- **There is almost no dead code.** A scan on the older tree found one unused property and eight
  helpers only tests call. Reduction has to come from structure, not from sweeping.
- **Tests are half the repo**, and much of their bulk is repeated setup and near-identical cases
  rather than distinct coverage.

Phase 1 records these numbers, plus comment-free "code lines", in the tracking table.

---

## 2. What must not break

1. **Every feature on Android and Linux desktop**, including the command line (`cli`).
2. **The architecture invariants in AGENTS.md**: library folder as source of truth, disposable
   index, `device.db` with real migrations and pinned hashes, write-once `.npn/`, journal through
   `JournalCoordinator` only, SHA-256 identity, merge semantics, fields as registry data.
3. **The measured gates**: long simulation green with `KnownIssues` empty; mutation score does not
   drop; `DeviceDatabaseSchemaTest`, `checkLocalization`, `checkFieldTypeBranches`,
   `LogMessageUserDataTest` stay.
4. **The safety rules typed detekt enforces**: cancellation (`runCatchingCancellable`,
   `NonCancellable` in a suspending `finally`), injected clock, no `runBlocking`/`println`/
   `GlobalScope`, the `Json {}` ban, `WhileSubscribedTimeout`.
5. **Journal wire format**: no new op, no changed op.

### Rules this plan deliberately changes

AGENTS.md welcomes a refactor in `core.app`, `core.index` and `core.journal` that makes the code
easier to reason about, on three conditions, and this plan follows them for every step there: its
own branch with no behaviour change mixed in; a long simulation run on fresh seeds green on the base
before starting and again on the branch; no drop in those packages' mutation score. `core.index` and
`core.journal` get no structural refactor at all (section 10).

The plan changes these rules, and updates AGENTS.md and `detekt.yml` in the same commit as the code:

- **"Leaf composables take state and an actions interface, never a viewmodel"** (AGENTS.md,
  Conventions) is narrowed by Phase 3.1 to composables that several viewmodels share or that a test
  renders on their own.
- the Compose ruleset's `ViewModelForwarding` and `ViewModelInjection`, which enforce that
  convention (nine suppressions today);
- the complexity caps where they force a split: `TooManyFunctions` (20 per file or class) and
  `LongParameterList` (nine parameters). Only eight suppressions name them today, so check during
  Phase 3 whether they actually shape the code before turning them off; `LongMethod` and
  `LargeClass` stay unless a spike shows the same.

Spotless and the formatting style stay as they are.

---

## 3. Gates

| Gate | Used by |
|---|---|
| **Fast** | every commit |
| **Suites** | every sub-phase, before its pull request |
| **Simulation** | any change under `core.app`, `core.sync`, `core.fs`: on the base before starting, and on the branch |
| **Mutation** | any change to `core` main code, any deleted `core` test |
| **UI** | any `composeApp` change |
| **Release** | once per phase that renames or merges classes |

One Gradle invocation at a time; builds queue for a machine-wide slot, so let a waiting build wait.
For the long ones, write the command and log path into section 13 and check the running process
before restarting.

```bash
# Fast: the pre-commit set, then the classes you touched
./gradlew spotlessCheck detekt checkLocalization checkFieldTypeBranches
./gradlew :core:desktopTest --tests '<classes you touched and their neighbours>'

# Suites (each line its own invocation)
./gradlew :core:desktopTest :composeApp:desktopTest
./gradlew :cli:test :desktopApp:test :buildSrc:test :buildSrc:detekt
./gradlew :core:testAndroidHostTest :composeApp:testAndroidHostTest
./gradlew compileDeviceTests :androidApp:assembleDebug
./gradlew :androidApp:lintDebug
./gradlew detektTyped

# Simulation: long run on fresh seeds (pick a first seed not used before; record it)
./gradlew --max-workers=8 :core:desktopTest -Pnpn.test.forks=8 \
  --tests 'dev.npn.core.sim.LibrarySimulationTest*' \
  -Dnpn.sim.seeds=500 -Dnpn.sim.steps=400 -Dnpn.sim.firstSeed=<n>
gh workflow run simulation.yml   # after the branch is pushed, for session/index/journal/fs/sync changes

# Mutation: one package at a time, compared with its Phase 1 baseline
./gradlew :core:mutationTest -Pnpn.mutation.packages=dev.npn.core.app
./gradlew :core:compareMutationScore -Pnpn.mutation.baseline=<baseline dir>/core.app.xml
```

- **UI:** walk the touched screens with the `driving-the-desktop-app` skill (never `mise hot`), and
  compare `ScreenshotCaptureTest` stills with the Phase 1 references (`refreshing-screenshots`
  skill for how to render them). A refactor leaves the stills pixel-identical or the difference is
  explained in the pull request.
- **Release:** `installBenchmarkRelease` on a device and a walk through the app
  (`testing-on-android` skill; DEVELOPMENT.md), `mise baseline-profile` to regenerate the profile,
  and a read of `androidApp/proguard-rules.pro` for names that moved. Needs a phone or emulator:
  if none is available, say so in section 13 and leave the phase open rather than skipping it.
- **CI:** a pushed branch is verified only when the `build` job on that commit reports.

Two extensions the gates need first (Phase 1):

- **Mutation baselines for more packages.** The default run covers `core.index` and `core.app`
  only; `core.journal` has to be named. Record baselines for `core.sync`, `core.mail`, `core.ai`,
  `core.pdf` and `core.settings` too (`-Pnpn.mutation.packages=…`), so Phases 4 to 6 are gated
  where they work.
- **`composeApp` has no mutation gate.** There, tests are restructured but no test case is dropped
  (Phase 6).

---

## 4. Phase 1: safety net and lint changes

Items 1 to 4 change no code and produce the references every later gate compares against.

1. Re-run the measuring script; if develop has moved, update section 1 and the baseline row.
2. Run and store a mutation baseline per package: `dev.npn.core.index`, `.app`, `.journal`,
   `.sync`, `.mail`, `.ai`, `.pdf`, `.settings`. Copy each run's
   `core/build/reports/pitest/mutations.xml` to a directory outside the worktree (it must survive
   `clean` and a worktree removal), one file per package, and write that directory's path and each
   package's score into section 13.
3. Run the long simulation once on untouched develop, so a later failure is known to be new.
   Record the seeds and the result.
4. Capture reference stills of every major screen with `ScreenshotCaptureTest`, stored beside the
   mutation baselines.
5. Branch `refactor/lint-rules`: turn off `ViewModelForwarding` and `ViewModelInjection` in
   `config/detekt/detekt.yml` (read the config's own notes first, as AGENTS.md asks), remove their
   `@Suppress` lines, and reword the "Leaf composables" convention in AGENTS.md as section 2 says.
   The complexity caps are decided in Phase 3, not here.
6. Branch `refactor/resource-imports`: switch the generated string-resource imports to one wildcard
   import per file (`…generated.resources.*`: 2,126 import lines in 172 files today, about 1.9k
   saved). Check first that Spotless/ktlint accepts it, and allow it for that package only if it
   does not. Nothing else becomes a wildcard: a star import ranks below a same-package declaration,
   so a wider change could silently rebind a name.

**Gate:** Suites for items 5 and 6. **Done when:** section 13 holds the baseline scores, the
simulation result, the paths of the stored baselines and stills, and both branches are merged.

---

## 5. Phase 2: one PDF and XMP implementation

Desktop (`org.apache.pdfbox`) and Android (`com.tom_roush.pdfbox`) each carry their own engine
(195 and 262 lines) and XMP reader/writer (57 and 67 lines). The four files are 581 lines together
and only partly alike, so this is a small win in lines; its value is that a PDF fix is made once.

- Move the shared logic to common code behind a small adapter each platform implements
  (`PdfBoxEngine`/`PdfBoxAndroidEngine`, `PdfBoxXmpIO`/`PdfBoxAndroidXmpIO`).
- Merge the two platforms' tests into `commonTest` where the adapter allows.

**Estimate:** 100 to 200 lines. **Gate:** Suites, Mutation (`core.pdf`), a bake and an XMP
round-trip on a device (`testing-on-android`). **Done when:** each PDF or XMP rule exists once and
both platforms' tests pass; if the two libraries' APIs differ too much for a clean adapter, drop
the phase and say so in section 13.

---

## 6. Phase 3: `composeApp` restructuring

The biggest structural win. Each step starts with a one-screen spike that is measured before the
rest follows; an estimate below is replaced by the spike's number. One branch per step (3.1 to
3.6), and within 3.1 and 3.2 one commit per screen or pane so a regression bisects to it.

Rules that hold throughout: every user-visible string stays a whole-sentence resource in all six
locales (`checkLocalization`); viewmodels still report through `MessagesViewModel`; keys still bind
through `keyShortcuts`; screens are still built from `ui/common` pieces.

### 3.1 Remove the forwarding layer

A screen takes its viewmodel as a defaulted `vm` parameter and hands its children state plus an
actions interface. There are 21 `*Actions`/`*Writes` interfaces in main code, and 33 test files
name one.

- Delete an interface where the viewmodel is its only implementation **and** no test or screenshot
  renders the composable without one; the composable then takes the viewmodel.
- Where a test fakes the interface, either keep it or move the test onto a real viewmodel over the
  shared fakes, whichever leaves less code. Expect a good share of the 21 to stay.
- Keep the interface where a leaf composable is shared by several viewmodels (the metadata editor in
  detail, peek and triage).

### 3.2 Declarative settings

`ui/settings` is the largest UI package (31 files, 8,631 lines) and keeps two descriptions of every
setting: the pane that renders it and the hand-written search index.

- Each setting is declared once (category, title, description, keywords, visibility, control); the
  pane layout and settings search both read that declaration.
- **Spike first:** convert one pane, measure, and check search results are identical.
- Fold the one-caller forwarders in `SettingsViewModel` into the declarations.

### 3.3 One metadata editor, simpler detail state

- Detail, peek and triage share one editor and one draft model; remove the state-projection and
  adapter layers between `DocumentDrafts`, `DocDetailViewModel`, `DocumentEditor` and `MetadataTabs`.

### 3.4 A shared management-list scaffold

- Tags, auto-match rules, fields, trash and the queue each rebuild search, empty state,
  create/edit/delete dialogs and reporting. Extract one scaffold in `ui/common`.

### 3.5 AI edit UI

- Collapse the duplicated preview and review plumbing in `ui/ai`.

### 3.6 Files follow concepts

- With `TooManyFunctions` gone, merge a file into its only caller's file when it has one caller and
  no life of its own. No bulk merge of `ui/common` into a dozen catch-all files: its pieces are
  shared, and one file per piece is how they are found.

**Estimate:** 6k to 12k lines of main code. **Gate per step:** Suites, UI. **Once at the end:**
Release (class names changed, so the baseline profile is regenerated). **Done when:** each of 3.1
to 3.6 is merged or recorded as dropped with its spike's numbers, and the stills match.

---

## 7. Phase 4: `core.app` session and facets

`LibrarySession` exposes 26 members, backed by 11 `*Impl` classes in `core.app`; each is declared in
`SessionGraph` (581 lines), again in `LibrarySessionImpl` (575 lines) and again on the interface,
and mirrored in `composeApp`'s `FakeSessionFacets` (824 lines) and in `core-testing`. The `cli`
module also runs on these facets, so its tests gate every merge too.

1. **Wiring once.** Merge `SessionGraph` and `LibrarySessionImpl` so a facet is constructed and
   exposed in one place. No behaviour moves.
2. **Fewer, cohesive facets.** Merge facets that are always used together and share dependencies.
   Decide each merge from the call sites, not from a target count; keep a facet separate when a
   viewmodel or the `cli` depends on it alone, since that is what keeps their fakes small.
3. **Interfaces only where substituted.** A facet with one implementation that no test fakes
   becomes a concrete class.
4. **Fakes shrink with the facets.** Keep hand-written fakes for viewmodel tests (a real in-memory
   session would make every one of them slower); delete each fake member the merges made redundant.

The facet contract in ARCHITECTURE.md (main-safe, typed outcomes, throws only for bugs) is
unchanged; ARCHITECTURE.md's package map is updated in the same commits.

Each numbered step is its own branch with no behaviour change, and follows AGENTS.md's three
conditions: long simulation green on the base before starting and on the branch, mutation score of
`core.app` not below its baseline.

**Estimate:** 3k to 6k lines across main and fakes. **Gate per step:** Suites, Simulation, Mutation
(`core.app`). **Done when:** a facet is declared in one place, and section 13 lists which facets
were merged and which were deliberately kept apart.

---

## 8. Phase 5: `core.ai`, `core.mail`, `core.sync`, `cli`

Each is a self-contained pass. Order by confidence: `core.ai` wrappers, `cli`, `core.mail`,
`core.sync` last.

- **`core.ai` and `core.app.aiedit`:** fold the single-purpose wrapper files into the client, chat,
  suggest and spend files they serve; unify the suggestion-application and queue-drain logic the
  edit queue, the edit run and the auto-enricher each carry.
- **One read path for the AI tools and the command line.** The library now has two agent-facing
  read surfaces built separately. The command line's `LibraryReads` (`cli/…/Library.kt`) is a thin
  interface over the session's facets: list by `LibraryFilter`, search, one document, history,
  tags, fields, field values, text, counts. `LibraryAiTools` (1,088 lines) answers the same
  questions by going to `DocumentDao`, `FtsDao`, `TagDao` and `DocumentFieldDao` itself, with its
  own query loops and its own liveness and review-state checks. Move the read interface into `core`
  (the `cli` keeps its gate and its read/write split, which `CommandBoundaryTest` pins) and rebuild
  the ten tools on it, so a rule such as "what counts as live" or "what needs review" is written
  once. **The ten tool names, arguments and result shapes the model sees stay as they are, and so
  does the command line's JSON** (`SKILL.md` is its published contract): the two share the read
  path, not their output types. Reducing the tool surface itself (10 to 3)
  changes what the assistant can do and no CI test can judge it; it is a separate product decision
  that needs a paid live evaluation (`NPN_LIVE_AI=1`) and the owner's go-ahead, so it is not part
  of this plan. `docs/AI_TOOL_DATA_GAPS.md` describes the ten tools as the assistant's whole data
  surface; keep it accurate.
- **`cli`** (5.5k lines main, 3.5k test): it depends on `core` alone and its last three commits
  already folded its one-caller helpers and shared its test client, so expect little beyond the
  shared read path above. `Socket.kt` (663 lines: framing, client, connection) and the
  reach/headless start-up logic are new, deliberate and well tested; leave their structure alone.
  The committed `SKILL.md` golden must come out byte-identical.
- **`core.mail`:** merge the overlapping DTO and state layers between service, transport, account
  and importer; simplify the repeated MIME-part handling in the Jakarta transport.
- **`core.sync`:** collapse intermediate plan and snapshot projections between planner, resolver,
  applier and pusher, keeping the planner a pure, separately tested decision model.

**Estimate:** 3k to 7k lines. **Gate per pass:** Suites, Mutation (that package), and for
`core.sync` and `aiedit` the Simulation plus `gh workflow run simulation.yml`. For the read path,
also: every existing `LibraryAiTools` test passes unchanged (they pin the result shapes), and
`:cli:test` with the `SKILL.md` golden untouched. **Done when:** each pass is merged or recorded as
dropped; no live AI call is needed for any of them.

---

## 9. Phase 6: test suite

Tests are restructured so the same checks take far fewer lines. A check is only removed where a gate
proves nothing is lost.

1. **Shared fixtures (all modules).** Replace repeated database, session and codec setup with
   builders in `core-testing` and each module's test helpers.
2. **Table-driven cases (all modules).** Groups of near-identical `@Test` functions over an
   input/output matrix (parsers, filters, validators, formatters, codecs, state transitions) become
   one table with a named row per case, so a failure still names its case.
3. **Remove subsumed example tests (`core` only).** A test goes only when all three hold:
   - the package's mutation score is unchanged without it, on a full PIT run;
   - the simulation demonstrably generates the operation it exercises;
   - it does not pin a named past bug. A regression test that reproduces a specific bug
     deterministically stays, whatever the score says.
4. **Recent bug-fix tests stay.** The roughly 3k lines of `core` tests develop gained from `fix/*`
   branches each pin a named bug, so step 3 does not touch them; steps 1 and 2 may still tighten
   their setup. Where one of those bugs can be expressed as a simulation operation or fault (AGENTS.md
   asks for that first), adding it to the simulation is welcome, and only then may the example
   test be weighed under step 3.
5. **`composeApp` and `cli`:** steps 1 and 2 only. No case is dropped, since no mutation gate
   covers them.

Work one package at a time, one branch per package, so a batch stays reviewable. A table-driven
rewrite keeps every case: count the `@Test` functions and rows before and after and put both
numbers in the pull request.

**Estimate:** 15k to 25k lines, most of it from steps 1 and 2. **Gate:** Suites after each batch;
Mutation after each `core` batch; Simulation once at the end. **Done when:** every test package has
been visited once and section 13 records its before and after.

---

## 10. Left alone, and why

| Not doing | Reason |
|---|---|
| Removing detekt or Spotless | They enforce the safety rules in section 2 and keep 47 worktrees formatted alike. Only the rules that force boilerplate go. |
| Joining wrapped parameter lists, repo-wide wildcard imports | Fewer lines, same code; a conflict with every open branch. |
| Deleting relevant comments | See "Comments" in section 12: comments are tightened, never emptied of information. |
| Restructuring `core.index` and `core.journal` | The highest-risk code with the least boilerplate; nothing found there is worth the exposure. |
| Reducing the AI tool surface | A feature change; see Phase 5. |
| Removing any feature | Out of scope. If a feature is a candidate for removal, that is the owner's call and a separate issue. |

---

## 11. Expected result

| Phase | Main | Test | Confidence |
|---|---:|---:|---|
| 1. Lint changes, resource imports | ~2k | <1k | High |
| 2. PDF/XMP | 0.1–0.2k | small | High |
| 3. `composeApp` | 6–12k | 2–4k | Medium; spikes decide |
| 4. `core.app` facets | 2–4k | 1–2k | Medium |
| 5. AI, mail, sync, cli | 3–7k | 1–3k | Medium to low |
| 6. Tests | 0 | 15–25k | Medium |
| **Total** | **13–25k** | **19–35k** | |

**32k to 60k lines, 16% to 30% of the Kotlin.** These are estimates, not measurements; each is
replaced by a spike's number as its phase starts. Half the repo is not reachable without the
cosmetic cuts section 10 rules out, or without dropping features or coverage.

---

## 12. Working rules

- **One concern per branch**, rebased on develop, merged `--ff-only`, with the commit message format
  from AGENTS.md. A push counts as verified when the CI run on that commit reports.
- **Announce wide changes.** Before a phase that touches many files (Phase 1 imports, Phase 3.1),
  check which open branches touch the same files and land it when few do.
- **A refactor commit changes no behaviour.** A bug found on the way becomes a simulation operation
  or a failing test first, in its own commit.
- **Stop rule.** If a step fails the Simulation or Mutation gate and the cause is not found, revert
  the step and record it here; do not weaken the gate.
- **Comments.** Applied to the files a phase touches, in a commit of their own, never as a
  repo-wide sweep:
  - a comment that only restates what the code does, or repeats a name or a type, is dropped;
  - a verbose comment is cut to its essential information, and every fact in it survives: the
    reason, the invariant, the ordering constraint, the bug or platform quirk it guards against,
    the reference to an issue or document;
  - when in doubt whether something is information, it stays;
  - a comment-only commit changes no code, so its diff can be reviewed for lost facts alone.
  Lines saved this way are not counted in section 11.
- **Docs move with the code:** AGENTS.md, ARCHITECTURE.md and DEVELOPMENT.md in the same commit as
  the change that outdates them.

## 13. Tracking (the checkpoint: keep it current)

**Next step:** the gates are done (simulation passed; no package's mutation score dropped beyond
PIT's timeout noise, see the `core.app` rows). Phase 6 step 3 (removing subsumed `core` tests) is
open; the branch is ready for review as it stands.

| Phase | Status | Main `.kt` | Test `.kt` | Total | Cut | Sim | Mutation |
|---|---|---:|---:|---:|---:|---|---|
| Baseline (`dd8a4e90`) | Recorded | 102,553 | 98,986 | 201,539 | 0% | passed | recorded |
| 0 (worktree) | Done | | | | | | |
| 1 | Done | | | | −1,951 | | |
| 2 | Dropped (spike +116) | | | | | | |
| 3 | Done: 3.1, 3.3–3.6 merged; 3.2 dropped | | | | −399 | | |
| 4 | 4.1 reverted after review, 4.2–4.4 skipped | | | | 0 | passed | noise only |
| 5 | Done: `core.ai`/`aiedit`, `core.mail`, `core.sync`; the shared read path dropped (spike +23) | | | | −54 main | passed | no drop |
| 6 | Steps 1–2 done for every module; step 3 open | | | | −3,272 | passed | timeout noise only |

### Stored references (fill in during Phase 1)

| What | Path or value |
|---|---|
| Mutation baselines directory | `~/.cache/npn-refactor/baselines/core.<package>.xml` |
| Scores on develop: index / app / journal / sync / mail / ai / pdf / settings | 68.4% / 58.2% (59.7% on a rerun) / 72.8% / 59.4% / 54.3% / 66.6% / 56.6% / 48.3% |
| Baseline simulation: first seed, seeds, steps, result | 7000000, 500, 400: passed (18 min, 8 forks) |
| Reference stills directory | `~/.cache/npn-refactor/stills` (develop), `stills-branch` (branch) |

### Log

One line per sub-phase as it finishes or is dropped: date, branch, pull request, lines before and
after, gates run and their results, and for a dropped step the spike's numbers and the reason.

| Date | Step | Branch / PR | Lines | Gates | Note |
|---|---|---|---|---|---|
| 2026-12-04 | 0 worktree | none | | | Files brought up to `dd8a4e90`; plan checked against it |
| 2026-12-04 | 1.5, 1.6 | `feature/major-refactor` | −1,951 | pre-commit, composeApp/desktopApp tests, Android compile, detektTyped: green | ViewModel rules off; resource imports one wildcard per file (ktlint `ij_kotlin_packages_to_use_import_on_demand`, detekt `WildcardImport.excludeImports`) |
| 2026-12-04 | 5 read path | dropped | spike +23 main | compile only | Spike moved `LibraryReads` into `core.app` and rebuilt `list_tags`/`get_document_text`: +178/−155 main, 30 test call sites (`toolSetFor`, `AiFacadeImpl(db, …)`) broken. The tools and facets differ in filters (lifecycle, OCR/review state, added range), totals, tie order, caps, history depth and error handling, so only three tools truly overlap. "Live" is already written once (`isLive`, `LIVE_DOCUMENT`). Found on the way: `AiFacadeImpl` reads `fieldDefDao().defs()` unfiltered, so hidden `emailMessageId` reaches the model (not filed: the user declined an issue) |
| 2026-12-04 | 2 PDF/XMP | dropped | spike 581 → 697 main | none (not compiled) | The two PDFBox builds are one API under two package names, so an adapter re-wraps nearly every call (the two adapters differ in 32 of ~140 lines); only ~60 lines per platform are rules. `expect`/`actual` class mapping cannot express the static calls (`Loader.loadPDF`, `JPEGFactory`, `COSName`). Android has no engine tests to merge |
| 2026-12-04 | 5 `core.ai`/`aiedit` | `46d2bdd4`, `0ca886dd` | −17 main | pre-commit, core/composeApp/cli tests, core host tests, detektTyped: green; long sim and `core.app` mutation pending | Folded `KoogChatHistoryMapper`, `AiModelCatalog`, `RoomAiLedger` into the files they serve; one `insertRun`; ids from `IdSource.Random`. The "duplicated apply/drain" hypothesis was wrong: run and queue already share `SuggestionRunner`, `ReviewProjector`, `ReviewApply`; the auto-enricher's write is a deliberate different policy |
| 2026-12-04 | 5 `core.mail` | `651b8298`, `de00d15f`, `1ae1adb3` | main −27, test +23 | pre-commit, core (incl. GreenMail)/composeApp tests, host tests, detektTyped: green; `core.mail` mutation pending | `MailMessage` now holds the `MailEnvelope` (headers read once); `MailTransport.testConnection` dropped; one tally, one guarded post-action path. "Repeated MIME handling" refuted: one walk already; the text/HTML filters differ on purpose. Persisted layers (cursor, account JSON) kept |
| 2026-12-04 | 5 `core.sync` | 2 commits | main −10 | pre-commit, core/composeApp tests, host tests, device-test compile, detektTyped, 40×300 simulation: green; long sim and `core.sync` mutation pending | Dropped `SyncAction.UploadObject`/`DownloadObject` (metadata transfers planned as paths and listing entries) and `TrashFile` (mtime never read). Hypothesis mostly refuted: each stage reads the previous one's types directly; `LocalSnapshot` stays as the planner's pure input. Note: `npn.sim.bisync` takes a percentage, and bisync never calls `core.sync` |
| 2026-12-04 | 4.1 wiring once | 1 commit | main −55 | pre-commit, core/composeApp/cli/desktopApp tests, host tests, device-test and Android compile, detektTyped: green; long sim and `core.app` mutation pending | `SessionGraph` folded into `LibrarySessionImpl`, built in the same order; `MailService` still built after `prepare()` (lateinit). `LibrarySessionImpl` carries `@Suppress("LargeClass")` (~690 lines, the one wiring place) |
| 2026-12-04 | 4.2–4.4 | skipped | 0 | | No merge passes the call-site rule: every candidate pair (`meta`/`tagAdmin`, `aiChat`/`aiSuggest`, `reviewConfig`/`storagePath`/`trashRetention`, `documents`/`tags`/`savedViews`, `ocr`/`work`) has a viewmodel or the cli using one alone; every interface has a test substitute |
| 2026-12-04 | 3.3 metadata editor | 2 commits | main −120, test +3 | pre-commit, composeApp desktop and host tests, detektTyped: green; stills byte-identical; UI walk of side panel, detail, triage | Merged `DraftEditing`/`DraftedActions`, dropped `MetadataTabsArgs`, three hand-built status bars → `EditorStatusBar`, `DocumentDraftHost`. Hypothesis mostly refuted: detail, side panel and peek already share `DocumentView`/`DocumentEditor`/`MetadataTabs` and one draft model. Found: `ScreenshotCaptureTest` fails on the base ("Swiping never brought Account statement on screen"), so `phone-details.png`/`phone-tags.png` are never produced. `DocPageState`/`DocPageActions` exist only for the `LongParameterList` cap |
| 2026-12-04 | 6 tests: journal, index, db | 3 commits | test −533 | pre-commit, core desktop and host tests, detektTyped: green; mutation of journal/index pending | `@Test`+rows 341 → 355 (no case dropped). `openedFromSchema` fixture; `IndexRig.imports`/`rebuiltState`/`indexed`/`rowOf`; DAO as class property; tables for FTS sanitizer, wire decode, HLC observe, v2 reader. Scenario and property tests left as they are |
| 2026-12-04 | 6 tests: other `core` packages | 9 commits | test −578 | pre-commit, core desktop (1,987 tests) and host tests, detektTyped: green; mutation pending | No case dropped (ai 134 → 154, xmp 24 → 25, security 27 → 29, pathrules 20 → 23, rules 8 → 16; others unchanged). `TempDirTest` base class replaces ~20 temp-folder blocks; `FakeSseGateway.serving`; tables with `withClue(name)`. Sync, mail service, prompt and pipeline scenario tests left as they are |
| 2026-12-04 | 3.2 declarative settings | dropped (branch `feature/declarative-settings` kept, 12 commits) | +136 main, +82 test | all green; 60 offscreen renders pixel-identical | All ten panes converted, but `ui/settings` main grew 7,959 → 8,095: the declaration helpers cost more than the hand-kept keyword lists they replaced (already guarded by `SettingsSearchCoverageTest`), and the larger panes read less like plain Compose. Search's subtitle changed for 35 of 1,254 queries (now pane order). Folding `SettingsViewModel` forwarders would move tested writes into composables. Its pinning test `SettingsSearchResultsTest` is `49b9da58` on that branch |
| 2026-12-04 | 3.4 list scaffold | 1 commit | main −16 | pre-commit, composeApp desktop (1,007) and host (763) tests, detektTyped: green; Activity renders byte-identical | Hypothesis refuted: no screen has a search field; loading, empty state, dialogs and reporting already come from `ui/common`; the four lists (card grid, reorderable list, tabs, sectioned feed) share nothing. Queue rows now built on `ActivityRow`. Trash card-list helper (+5) and a shared top bar (~+15) dropped |
| 2026-12-04 | 3.5 AI edit UI | 1 commit | main −55 | pre-commit, composeApp desktop and host tests, detektTyped: green; UI walk of setup, interactive and background review against a local mock endpoint | Hypothesis refuted: both review paths already share `ReviewController`, `ReviewViewModel`, `ReviewBatchState` and the review UI; the preview belongs to setup only. Removed `AiEditSetupActions` (one implementation, no test renders the form alone) |
| 2026-12-04 | 6 tests: cli | 2 commits | test −265 | pre-commit, `:cli:test` (122 tests, unchanged), detektTyped: green; `SKILL.md` byte-identical | `rigTest`, `Ran.exits`, `Ran.status` (parses the JSON), `CliRig.settings`, `withTempDir`; wait limits as rows |
| 2026-12-04 | 3.1 forwarding layer, 3.6 files | 11 commits | main −208 | pre-commit, composeApp desktop (1,007) and host tests, Android compile, desktopApp tests, detektTyped: green; 6 stills byte-identical; UI walk of library, triage, tags, trash, rules, devices, upcoming | Removed `TrashWrites`, `DeviceActions`, `RuleListActions`, `UpcomingActions`, `TagWrites`, `TagSelectionActions`, `LibraryActions`, `TriageActions`. Kept 12 that a second implementation, a shared leaf composable or a test fake needs. `TooManyFunctions.allowedFunctionsPerClass` 20 → 40: the interfaces only kept `LibraryViewModel` (36) under the cap through `ignoreOverridden`. Merged `DocumentPagerPage.kt`, `WriteBlockActions.kt`; other one-caller files have their own test or a stated reason |
| 2026-12-04 | 6 tests: composeApp | 10 commits | test −731 | pre-commit, composeApp desktop (997) and host (748) tests, detektTyped: green; stills pending | `@Test`+rows 1,035 → 1,043 (the test-count drop is tests folded into rows). `FakeSessionTest` base class; shared steps and `SceneTesting` helpers; tables for export names, review migrations, what's-new gate, lock decisions. Five trial tables reverted as not shorter |
| 2026-12-04 | 6 tests: `core.app` | 1 commit (9 squashed) | test −1,165 | pre-commit, core desktop (1,967) and host tests, detektTyped: green on `21f9c7d6`; `core.app` mutation pending | `@Test`+rows 618 → 620. `AppSessionRig` fixtures (`addPdf`, `imported`, `rowOf`, `fieldsOf`, `documentList`, `tagList`), `enricherTest`/`queueTest`, tables in the verifier and edit-run scope tests. The nine steps are squashed into one commit: between them they failed 10 `SyncScenarioTest` cases (a rig member named `importPdf` hid the sync tests' extension), and every commit should pass so that bisect works |
| 2026-12-04 | Suites on `cbb193a8` | `feature/major-refactor` | | pre-commit, core desktop (1,967 tests, 0 failures), composeApp desktop and host, cli, desktopApp, buildSrc, Android device-test compile and debug build, `lintDebug`, detektTyped: green | Stills: the six the capture produces are byte-identical to develop's; both stop at the seventh (pre-existing failure) |
| 2026-12-04 | Long simulation on `cbb193a8` | `feature/major-refactor` | | seeds 7000500–7000999, 400 steps, 8 forks: passed | |
| 2026-12-04 | Mutation `core.journal` | `feature/major-refactor` | | 72.8% (511/702) → 73.4% (515/702): no drop | |
| 2026-12-04 | Mutation `core.app` | `feature/major-refactor` | | 58.2% (1583/2718) → 58.0% (1572/2712): **dropped**; `aiedit` 76.8% → 77.0% | `LibrarySessionImpl`+`SessionGraph` together 171 → 169 killed, 184 → 180 survived (the fold is about neutral). Every other lost kill is a mutant that timed out on develop and survived here, in classes whose source did not change (`DocLifecycleImpl`, `MetadataWriterImpl`, `FieldRegistryImplKt`, `BakeRelink`, `SessionDeps`); one of them, `renderParallelism` → 0, is equivalent (`RenderGate` coerces it to 1). TIMED_OUT 71 → 55 overall. To rerun alone on both trees before calling it noise |
| 2026-12-04 | Mutation `core.index`, `sync`, `mail`, `ai`, `pdf`, `settings` | `feature/major-refactor` | | index 68.4% → 69.2%, sync 59.4% → 59.4%, mail 54.3% → 54.6%, ai 66.6% → 66.7%, pdf and settings unchanged: no drop | |
| 2026-12-04 | Review fixes | 3 commits | | `5366e583` reverts 4.1 (the `SessionGraph` fold: a 1,100-line class under `LargeClass`, a `lateinit` mail service, impl types on the facets, for −55 lines); `28043378` restores two checks the test rewrite weakened (MIME envelope read failure, the U+FEFF escape) and closes four test traps; `0ff32218` regenerates the baseline and startup profiles on a OnePlus CPH2653. Full core suite, the changed classes, detektTyped: green | The profile generator's startup journey cannot grant all-files access on OxygenOS (injected taps on that switch are ignored); it was flipped by hand |
| 2026-12-04 | Mutation `core.app` again, after the revert | `feature/major-refactor` | | develop twice: 1,583 and 1,622 of 2,718 (TIMED_OUT 71 and 148); branch: 1,571. Targeted on `MetadataWriterImpl`, `DocLifecycleImpl`, `BakeRelink`: develop 273, branch 274, branch with develop's five rewritten test files 273 of 431 | No test lost a kill: the six mutants that timed out in both develop runs and survived on the branch do not time out on develop when run alone. The package score moves by ±40 with PIT timeouts, so a single-run comparison cannot gate `core.app` |
| 2026-12-05 | Review round 2 | rebase, 3 commits | | Rebased onto `origin/develop` (`16b0faa8`) with the nine `core.app` test steps squashed, so every commit passes; review fixes (whole-suggestion check, the mail connection test's close and failed open, fixtures defaulting to the test's shared fakes, the full list of kept actions interfaces); a test that a fill-only edit adding nothing runs no follow-up. Pre-commit, the changed core classes, composeApp desktop (997) and host (748), detektTyped: green | A bisect over the five rewritten test files (develop's version of one at a time) restored no kill: `DocEdit.isEmpty`'s always-false mutants were only ever killed by a timing-dependent hang, on develop and on the branch; the new test kills both by assertion. `eInvoiceFieldsOn:169` is the empty-collection shortcut inlined from `any`, an equivalent mutant |
| 2026-12-06 | Mutation `core.app`, final | `feature/major-refactor` | | Kills only: 1,514 of 2,718 (develop 1,510 and 1,473); with `aiedit`, 1,855 of 3,174 (develop 1,849 and 1,810). Counting timeouts: 1,572 (develop 1,583 and 1,622), with 57 timeouts against 71 and 148 | Of the mutants develop killed outright in both runs, the branch lost one in unchanged code: `seedFieldRegistryIfNeeded:51`, a suspend function's return replaced with null, which only fails a test when the call happens to suspend (its killing test is unchanged). Seven more are `AiEditQueue`/`AiEditRun` lines the branch shifted; two are still killed, by timeout. No real drop |

### Running long jobs

Command, log path and start time of any simulation or mutation run in progress, so the next
session checks it before starting another.

- 2026-12-04 11:05: `~/.cache/npn-refactor/run-baselines.sh` (detached) in the worktree
  `~/.cache/npn-refactor/baseline-worktree` at `dd8a4e90`: the long simulation, then one PIT run
  per package. Progress: `~/.cache/npn-refactor/logs/status.txt`; logs beside it. The script died
  after the simulation passed (memory pressure); the PIT runs were restarted at 12:10 as the
  systemd user unit `npn-mutation-baseline` (`~/.cache/npn-refactor/run-mutation.sh`).
- 2026-12-04 12:26: the journal PIT baseline and the branch's long simulation (`npn-sim-branch`, first
  seed 7000500) were both lost when the kernel killed the shared Gradle daemon at the
  `npn-gradle.slice` cap (19 GiB) while six delegates were building; the PIT run had also been
  timing mutants out under the load, which would skew its score. Both are to be rerun alone, once
  the delegates are done: the PIT baselines on `baseline-worktree`, then the branch simulation and
  the branch PIT runs, each with nothing else building.
- 2026-12-04 15:10: the final gates, one at a time, as the systemd user unit `npn-gates`
  (`~/.cache/npn-refactor/run-gates.sh`): every suite on the branch, the stills on branch and
  base, the eight PIT baselines on `baseline-worktree`, the long simulation on the branch (first
  seed 7000500), then the eight PIT runs on the branch, each followed by `compareMutationScore`.
  Progress: `~/.cache/npn-refactor/logs/gates-status.txt`; one log per step beside it.
- 2026-12-04 20:21: `npn-followup` (`~/.cache/npn-refactor/run-followup.sh`) waits for `npn-gates`,
  then checks the review's test fixes: the pre-commit set, the mail/xmp/fs, `DocDetail*` and
  `HeadlessTest` classes, and detektTyped. Progress: `~/.cache/npn-refactor/logs/followup-status.txt`.

# Mutation testing

Line coverage (kover) says a line ran. It does not say a test would notice the line being wrong.
Mutation testing measures that: [PIT](https://pitest.org) makes one small change to the compiled
code at a time (a negated or removed condition, a changed boundary, a removed call, a constant
return), runs the tests that cover the changed line, and records whether any of them failed. A
change no test notices is a *surviving mutant*: a place where the code could be wrong and the suite
would still pass.

It runs over `core`'s `desktop` target, where the session, coordinator, indexer, import and
lifecycle code lives and where most of the review rounds' bug fixes landed. It is slow, so it never
runs in `check`, `allTests` or `ci.yml`: run it on demand, through `.github/workflows/mutation.yml`
(`workflow_dispatch` only) or, for a few named classes, locally.

## Running it

**Full runs go to GitHub, never to a laptop.** All three packages take about 140 minutes of mutating
at two test processes, and a laptop doing other work makes more mutants time out.

```
# The measurement: core.index, core.app (with core.app.aiedit) and core.journal, compared with the
# commit the branch left develop at.
gh workflow run mutation.yml --ref <branch>

# Feedback on the classes a branch changed, compared with nothing.
gh workflow run mutation.yml --ref <branch> -f since=origin/develop

# Other packages, each with its subpackages; compared with nothing.
gh workflow run mutation.yml --ref <branch> -f packages=dev.npn.core.sync
```

Locally, name a few classes:

```
mise mutation 'dev.npn.core.index.MetadataAccumulator*'
./gradlew :core:mutationTest '-Pnpn.mutation.classes=dev.npn.core.index.MetadataAccumulator*' \
    -Pnpn.mutation.threads=4
```

`npn.mutation.classes` takes a comma-separated list of qualified class names, each with an optional
`*` at the end (`Indexer*` takes in `IndexerKt` and any other name it starts), or a package's classes
(`dev.npn.core.pathrules.*`). It wins over `since`. `npn.mutation.packages` takes package names, without
the `.*`. The number of test processes is half the cores unless `npn.mutation.threads` says
otherwise; each takes up to 768 MB of heap on top of Gradle's, so lower it on a busy machine.

The report is `core/build/reports/pitest/index.html`, with `mutations.xml` beside it for scripts.

Which run a branch needs before it is done: AGENTS.md, "Bugs, reviews and done".

## The full run on GitHub

1. **Six shards at once.** `-Pnpn.mutation.shard=2/6` mutates one share of the classes; a class goes
   with its nested classes to exactly one shard. `core/mutation/costs.tsv` holds what each class
   costs, so that the shards take about as long; a class it lacks is priced by its size. An old table
   only makes the shards uneven. Refresh it when they are, from a full run's report:
   `./gradlew :core:updateMutationCosts -Pnpn.mutation.report=<mutations.xml>`.
2. **One report.** The shards' reports are joined into the artifact `mutation-report-<commit>`, kept
   30 days: `mutations.xml`, and each shard's HTML under `shards/`. The join fails when a shard is
   missing, cut short, split the classes differently or mutated a class that is not its own.
3. **One baseline per commit.** The run compares with the commit the branch left `develop` at
   (`-f base=<ref>` picks another, for a branch on top of a branch). If any run already measured that
   commit, its report is used; if one is measuring it, the run waits for it; otherwise it starts one,
   titled "Mutation baseline <commit>". So nobody starts a baseline by hand, and nothing cancels one.
   A branch measured on its last commit and then merged with `--ff-only` is the next baseline.
4. **Reruns.** One run of each version proves nothing (below), so every method with a mutant
   that differs, or with changed code, is mutated three times more on both versions, in jobs of their
   own. Of 5,661 mutants, two runs of the same code disagreed on 36.
5. **The verdict** is in the run's summary: each package's score, and by name the mutants no longer
   detected, those of changed code no test notices, and those the runs disagree on.

The run fails when a score dropped and the reruns confirm it, and when it could not compare: then
the summary says NOT COMPARED. Fix or wait out the cause and use "Re-run failed jobs", which keeps
the shards that finished. A run on `develop` or `main`, or with `-f commit=<sha>`, only measures, and
says that nothing was compared; if the commit was measured before, it stops there.

### Why one run is not enough

PIT counts a timeout as a kill, and which mutants time out depends on the machine's load; other
mutants are killed only when a test's coroutines happen to interleave a certain way. Two runs of the
same `develop` code gave `core.app` 1,510 and 1,473 outright kills and 71 and 148 timeouts (#144).
So a mutant is judged over all four runs of a version:

- Every run detected it, or none did: settled. It counts as lost when the baseline always detected it
  and this version never did, and as gained the other way round.
- Tests failed on it in some runs only: unsettled. It counts alike for both versions, or not at all
  in changed code, and the summary names it. A test that now catches a fault only sometimes ends up
  here rather than failing the run, so read that list.
- It timed out in some runs and survived the others, and no test ever failed on it: the timeout was
  load, and it does not count as detected against a version that kills it.

A mutant that is killed by chance looks lost at most once in 256 comparisons, at the worst odds
(half the time in both versions), and fails the run only when its package's score drops with it.

Mutants are matched by class, method and what they change, in bytecode order, not by line. A method
with another number of the same mutants counts as changed code: its mutants have no counterpart and
just count towards the score. Adding a lambda renumbers the ones after it, so the list can then name
a loss and a gain that are the same mutant; the score is not affected.

## How it is set up

- `MutationTestTask` (`buildSrc`) runs PIT's command-line jar (`pitest` in
  `gradle/libs.versions.toml`) as a `JavaExec`. The pitest Gradle plugin assumes a plain JVM
  project; `core` is multiplatform, so `core/build.gradle.kts` hands the task the `desktop` main
  compilation's class directories (what may be mutated), the `desktopTest` task's classpath (what
  the tests run with) and the compilation's source directories (for the report).
- Tests: every test class under `dev.npn.core` that `:core:desktopTest` runs (JUnit 4), so a
  session test can kill a mutant in the indexer. PIT runs, per mutant, only the tests that cover
  its line, fastest first, and stops at the first failure.
- Mutators: PIT's `DEFAULTS` group (since 1.20 it removes conditions instead of negating them,
  which produces fewer equivalent mutants).
- Kotlin noise left out:
  - calls into `kotlin.jvm.internal` (the `Intrinsics` null checks on parameters and platform
    types) and `kotlin.ResultKt` (the coroutine state machine's result check) are never removed;
  - the generated members of data classes (`equals`, `hashCode`, `toString`, `componentN`, `copy`)
    are not mutated; the target packages write none of these by hand;
  - generated classes are not mutated: kotlinx.serialization's `$$serializer`, Room's `_Impl`, the
    `$WhenMappings` and `$EntriesMappings` lookup tables;
  - PIT's own Kotlin filter (on by default) drops mutants on compiler-generated code without a line.
- A mutant can crash a test process in native code (the bundled SQLite); PIT counts that as a kill.
  The crash log goes to `core/build/tmp/mutationTest/`, and no core dump is written.

Excluded test classes, and why:

- `dev.npn.core.sim.*` (the library simulation and its harness test): its steps run concurrently,
  so whether it kills a mutant can change between runs, and it is slow by design. The simulation
  is a different measure of the same code; see [SIMULATION.md](SIMULATION.md).
- `dev.npn.core.ai.LiveEndpointProbeTest`: it calls a paid endpoint when `NPN_LIVE_AI` is set and
  is skipped otherwise.

`ReconcilePerfTest` stays in: despite its name it counts reads, not time, and it is fast.

## Where the survivors are

Most survivors sit in a few large classes, which are the ones worth watching when their code or
tests change: in `core.index`, `JournalCoordinator`, `ImportService`, `Indexer`, `FoldProjection`
and `MetadataAccumulator`; in `core.app`, `LibrarySessionImpl` (the lowest score of the large
classes), `MetadataWriterImpl`, `DocLifecycleImpl` and `DocContentFacadeImpl`; in `core.journal`,
`FoldedState`, `EventDecoderRegistry` and `JournalEventSerializer`. `core.app` also has the most
mutants without coverage, so its score sits below its strength.

## Reading a report

- **Killed**: a covering test failed. **Timed out**: the mutant made a test hang (for example a
  removed loop exit); PIT counts it as detected. **Survived**: every covering test passed. **No
  coverage**: no test ran the line at all; kover shows these too.
- **Mutation score** = (killed + timed out) / all mutants. **Test strength** = the same over the
  mutants that some test covers; it says how good the tests are where they exist, while the score
  also counts the code no test reaches.
- `index.html` lists packages, then classes; a class page shows the source with each line's
  mutants. Green lines had every mutant killed, red lines have a survivor; hover a line's number of
  mutants for what each one changed and which test killed it.
- Some survivors are not test gaps:
  - **Equivalent mutants** change nothing observable. A `>` becoming `>=` between two HLCs is one:
    no two events share an HLC. A boundary change on a size check whose other side cannot occur is
    another.
  - **Inlined code**: a mutant on a line number past the end of its file is in an `inline`
    function's body (from the standard library or from this code base) as compiled into this
    class. The report cannot show its source; the method name says where it was inlined.
  - **Defensive code**: a `require`/`check` whose failing case no caller can reach.
  - **Logging and diagnostics**: a removed log call, or a message string replaced with `""`.
  - **`Unit` returns of suspend functions**: "replaced return value with null" on a suspend
    function that returns `Unit` (compiled to return `Object`) changes nothing a caller reads.
    A good share of the survivors in the large classes are this kind.
- The ones worth a test are where a survivor means wrong data could be written or kept: a
  comparison of hashes, sizes or HLCs, a settle or staleness check, a lock or ordering branch, a
  "skip when already applied" short-circuit, a guard before a move or delete.

## When to run it

- After changing tests for the index, session or lifecycle code: did the survivors in that class
  go down?
- Before trusting a refactor of a class whose survivors you know: the survivors are what the
  suite would let a refactor change.
- Before calling a branch that changes `core` done: AGENTS.md says which run it needs.

## A change's classes only

```
./gradlew :core:mutationTest -Pnpn.mutation.since=origin/develop
```

mutates only the classes of core's main sources (`commonMain`, `jvmSharedMain`, `desktopMain`) that
changed since the branch left that ref: a file `Indexer.kt` stands for `Indexer*`, its file class
and nested classes included. It shows the survivors a change left behind; `mutation.yml` takes the
same as its `since` input, which is where to run it when more than a few classes changed. It is
feedback, not the measurement: it says nothing about a test weakened outside those classes.

To measure a change to a few classes without a run over their packages, name the classes and run
them before and after the change, then compare the two reports:

```
./gradlew :core:mutationTest -Pnpn.mutation.classes=dev.npn.core.index.MetadataAccumulator*,dev.npn.core.index.SourceSetValidator*
cp core/build/reports/pitest/mutations.xml /tmp/before.xml
# ... the change ...
./gradlew :core:mutationTest -Pnpn.mutation.classes=dev.npn.core.index.MetadataAccumulator*,dev.npn.core.index.SourceSetValidator*
./gradlew :core:compareMutationScore -Pnpn.mutation.baseline=/tmp/before.xml
```

`compareMutationScore` prints each package's score in both runs and the mutants that changed, and
fails when a score dropped. With one run of each version that is a suspicion, not a finding: run
both again before calling it a drop, or noise. Compare runs over the same classes: a package mutated
only in part looks like a drop or a gain that is not there.

PIT's own incremental analysis (`--historyInputLocation`) is not available: the PIT version used
here (1.30) leaves it to arcmutate's commercial history plugin, and without that plugin stops with
"History has been enabled but no history plugin has been installed".

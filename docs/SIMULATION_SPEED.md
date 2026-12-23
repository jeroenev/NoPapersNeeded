# Library simulation: keep it, speed it up, or replace it?

An investigation of what the library simulation (docs/SIMULATION.md) costs, where its time goes,
what it has found, and what could replace or complement it. Measured on 2026-12-04 at `dd8a4e90`
(branch `investigate/simulation-speed`). Production code was not changed.

**Short answer.** Keep it. It is the only check that found the multi-device data-loss bugs. It
gets no faster by fixing the harness. The checks are about 16% of a seed's CPU, and most of that
is the rebuild oracle, which is the code under test reopening the library. Nearly all the rest is
the code under test itself: the session, Room/SQLite, rescans, reconcile passes. The
cost problem is how often and how serially it runs. Fan the long run out over parallel CI jobs,
give it a time budget instead of a seed count, run it once per branch instead of per commit, and
make "done" an explicit seed budget with a stated confidence. Real per-seed speedups need
performance work in `core.index`/`core.app`/`core.journal` (periodic reconcile, the reconcile
pass's queries, path classification), under the stability rules. That is worth roughly 20–40% and
helps devices too.

**Implemented on this branch** (ranks 1–4 below): `simulation.yml` runs 300 seeds over six jobs,
each under a time budget (`npn.sim.budgetMinutes`), with a summary job that is green only when every
seed asked for ran and passed; failed runs keep their traces 30 days; AGENTS.md asks for one long
run per branch, on its last core commit, and defines done as those 300 seeds passing. Sections 3
to 6 are the analysis as it was before these changes.

## 1. Measurements

### How it was measured

The profiling instrumentation lives in `docs/simulation-speed-profiling.patch`. It is test code
plus two lines in `core/build.gradle.kts`, and is not merged: it pushes three sim classes over
detekt's `LargeClass`. Apply it with `git apply docs/simulation-speed-profiling.patch`.

It adds:

- **`SimProfile`.** Wall and per-thread CPU time per phase (the simulation runs on one thread), per
  op kind, and per 100-step bucket, printed per shard with `-Dnpn.sim.profile=true`.
- **Per-seed CPU time** on the shard's timing line.
- **Prototype knobs:**
  - `-Dnpn.sim.quiesceEvery=<n>`;
  - `-Dnpn.sim.repeat=<n>`, which runs each seed n times in one JVM to isolate JIT warm-up;
  - `-Pnpn.test.jvmFlags=<flags>` and `-Pnpn.test.heap=<size>` for the test JVMs.

None of this draws from a seed's random streams, so a seed runs the same steps with it on.

```
# Phase profile + JFR (the "profile" run below)
./gradlew --max-workers=8 :core:desktopTest -Pnpn.test.forks=8 --tests 'dev.npn.core.sim.LibrarySimulationTest*' \
  -Dnpn.sim.firstSeed=5000 -Dnpn.sim.seeds=16 -Dnpn.sim.steps=400 -Dnpn.sim.profile=true \
  -Pnpn.test.jfr=<dir> "-Pnpn.test.jvmFlags=-XX:FlightRecorderOptions:stackdepth=1024"
# Variants: add -Dnpn.sim.repeat=2 | -Dnpn.sim.quiesceEvery=80 | -Dnpn.sim.quiesceEvery=400 |
#   "-Pnpn.test.jvmFlags=-Dkotlinx.coroutines.debug=off -Dkotlinx.coroutines.stacktrace.recovery=false" |
#   -Dnpn.sim.firstSeed=6000 -Dnpn.sim.seeds=64 -Dnpn.sim.steps=100
```

**Mind the machine.** The laptop has an Intel Core Ultra 7 265H: 16 logical CPUs, of which 6 are
performance cores and 10 are efficiency cores. Another worktree's mutation run shared it for most
of the session, at a load average of 15–38. CPU time itself inflates under that contention: the
same 10 CI seeds cost 6.1 s CPU per seed at load 15 with 2 forks, and 16.6 s at load 38 with 8
forks. Absolute numbers below are therefore pessimistic. Each comparison is between runs of the same
seeds back to back, and repeating the identical run moved total CPU by 4.7%, which is the noise
floor.

### Cost today

| What | Measured |
|---|---|
| Local long run, 32 seeds × 400 steps, 8 forks, moderate load | 94 s wall; 18.7 s wall / 16.1 s CPU per seed |
| Same, heavy load (load average ~26) | 163 s wall; 31 s wall per seed |
| Implied local 500 × 400 run (the AGENTS.md command) | ~18 min in good conditions, ~36 min under load |
| Fixed Gradle and JVM overhead per local invocation, compile from cache | ~25 s |
| Per-seed cost on the hosted runner (120 seeds × 400 steps, from run artifacts) | mean 14.8 s, median 13.1 s, p90 25.4 s, max 38.3 s |
| `simulation.yml`, 60 × 400 (3 recent runs) | compile step 181–260 s, of which ~110 s is Gradle configuration (no configuration cache) and the rest compiling 21 tasks (no build-cache hits on a branch); simulate step 358–603 s |
| `simulation.yml` history, 2026-10-25 to 2026-12-03 | 240 runs on 121 commits, 53.5 runner-hours, median 13.4 min, p90 25.5 min. 147 of them on one day (2026-11-27). 78 failed, 12 of them by timeout, which wasted the whole run. |
| CI `Library simulation` job (10 × 250) | 0.7–4.5 min, in parallel with "Desktop tests" (~6 min) and "Android build" (~9.6 min). It is never the job PRs wait on. |
| Shard balance (seeds dealt round-robin over 8 classes) | slowest shard 12–25% above the mean on 16–32-seed runs. 6 forks took 153 s against 94 s for 8 forks, because two forks each run two classes back to back. |

### Where a seed's time goes, by phase

From `SimProfile`'s main-thread CPU time over 16 seeds × 400 steps (5000–5015, 8 forks; 341 s
CPU in total). Phases nest, and a phase includes the session work it drives.

| Phase | CPU share | Notes |
|---|---|---|
| Replica steps (generator op plus its cheap checks) | 30.9% | ~21 ms per step. The cheap checks are 1.8%, the generator's snapshot 0.6%, planning 0.3%. |
| Sync-tool steps (Syncthing-like and cloud) | 9.2% | Mostly the sessions ingesting what lands. |
| Checks across replicas, per step | 0.5% | |
| **Quiescence**, every 40 steps and at the end | **57.4%** | 1.0–1.3 s each |
| ↳ `passRestoreWindow` | 27.9% | Second run with finer timers: the sync round before the day 13.5%, the virtual day itself 14.2% (334 ms per call), the rescans 1.4%. |
| ↳ checks at rest | 12.9% | The rebuild oracle is 10.5% (open 5.5%, its first rescan 4.3%); Verify 0.9%; the rest ~1.5%. |
| ↳ letting deliveries land first, settle, full-sync rounds | ~17% | |

The `ADVANCE_DAY` op costs 417 ms per call and `ADVANCE_TICK` 129 ms. A virtual day is expensive
because of what fires in it: each session's 15-minute periodic metadata reconcile (96 a day per
replica, each a full `runReconcilePass`), queue kicks, and the per-minute reminder and cloud
due-check ticks.

### Where it goes, by subsystem

JFR profile of the same run with 1,024-frame stacks; Java samples every 10 ms and native samples
every 20 ms, weighted accordingly. Inclusive means the share of samples with that code anywhere on
the stack, so the shares overlap.

| Subsystem | Share | Notes |
|---|---|---|
| Room + SQLite | 48% inclusive; 30.5% in SQLite's native code alone | About a quarter of the native time is statement preparation (`nativePrepare`). Top statements: `MetadataProjectionDao.allSources` (14% of native), `upsertState`, `DocumentDao.getByDocIdsChunk` / `getByDocId`. Top callers: `MetadataAccumulator.runReconcilePass` and `OcrPipeline.reconcileSidecars`. |
| In-memory file system | 20% inclusive | Mostly the callers it resumes after its simulated latency. Its own listing code (`entriesUnder`, a `TreeMap` prefix walk) is ~5%. |
| Rescans (`Indexer.scan`) | 12.8% | |
| Reconcile passes | 11.4% | |
| Path classification (`NpnPaths`/`JournalPaths`, mostly regexes) | 10.8% | |
| OCR pipeline | 8.7% | |
| Journal decode | 7.7% | |
| Session open | 6.4% | Mostly the rebuild oracle's |
| SHA-256 | 3.0% | |
| Journal encode | 2.9% | |
| Cloud sync engine | 2.7% | |
| Coroutine machinery (self time) | 12% | 200,000 scheduler advances per seed: `SimWorld.drive` steps in 5 ms slices for its first 10 s. |
| PDF handling | ~0 | `SimPdf` is a few hundred bytes of text |
| Real file I/O | ~0 | Only a hard crash's database images, on `/dev/shm` (0.8% of SQLite samples) |
| GC | ~1.5–2% of wall | ~1 s of pauses per ~65 s JVM; heap peaks at 150 MB of the 512 MB limit |

### Cost grows with the library

Step cost per 100-step bucket (wall time, 32 seed-runs): 116 s, 183 s, 192 s, then 262 s for steps
301–400. The last bucket costs 2.3× the first (the first is also inflated by warm-up). Libraries
stay small: about 45 live documents per replica at the end. The cost comes from journal and
library size feeding every rescan and reconcile pass.

### Experiments (same 16 seeds × 400 steps unless noted; total main-thread CPU)

| Variant | CPU | Change | What it means |
|---|---|---|---|
| Baseline | 341.3 s | — | |
| Same run again (noise) | 357.5 s | +4.7% | The noise floor |
| Each seed run twice in one JVM, the second time | 247.8 s against 357.5 s | **−31%** | JIT warm-up. Even a JVM's third and fourth seed-runs are still 25% faster on re-run. |
| `kotlinx.coroutines.debug=off`, stack-trace recovery off | 329.1 s | −3.6% | Within the noise; not worth it |
| `quiesceEvery=80` | 291.8 s | **−14.5%** | Half the rests. Steps get dearer: 25 ms against 21 ms each. |
| `quiesceEvery=400` (final rest only) | 250.5 s | **−26.6%** | The upper bound of what fewer rests can save |
| 64 seeds × 100 steps, the same 6,400 seed-steps | 280.8 s | −17.7% per step | Short seeds are cheaper per step, but the final rest is 23% of their CPU. |
| JDK AOT cache (`-XX:AOTCacheOutput`/`-XX:AOTCache`), CI seeds, 2 forks | no change | — | The cache never got written: Gradle's test workers do not exit the way the training run needs. Not pursued. |
| 6 forks against 8 forks, 32 seeds | 153 s against 94 s wall | — | The fork count must divide the 8 shard classes. |

## 2. Question 1: do we need simulations at all?

**Yes. The app's main risk is losing a user's documents across devices, and the simulation is the
only check that has found those bugs.** It is, however, run far more often and more serially than
its yield justifies.

What it found, from git history, issues and PRs since its introduction on 2026-10-18:

- **About 40 production bugs.**
  - About 12 are real or near losses of a document's last copy. Examples:
    - two devices with different storage-path intents each deleting the other's copy (`44411dac`, seed 140);
    - the restore window counted from the trash's HLC, with a purge taking the last copy (#71, seed 1247973);
    - a split's rollback deleting parts already synced (#73);
    - a bake deleting a synced temporary file that was the only copy (`dccb8d21`);
    - a purge deciding on a stale journal (`7d6bc778`, seed 6600246);
    - the keep purge racing another device's restore (#87, seed 6600248);
    - delete-for-good unlinking a file a sync tool had just renamed into place (#107, seed 20196);
    - importing a trashed document's bytes deleting the trash copies (`157ca912`, seed 1248230).
  - About 18 are divergence or wrong-state bugs, among them the manifest naming the wrong file
    (#98), which made the replicas never converge.
  - About 10 are cosmetic, mostly false `ERROR` logs from bake recovery.
- **By class:**

  | Class | Bugs |
  |---|---|
  | Check-then-act races against the sync tool or a concurrent operation | ~12 |
  | Multi-device ordering and retention | ~10 |
  | Crash or fault recovery | ~10 |
  | Rebuild or convergence oracle | ~6 |
  | Plain logic | ~5 |
  | Pure fold or merge (OR-set, HLC) | **0** |

- **Could something cheaper have caught them?**
  - About 24 of the 40 plausibly yes: a fault-injection unit test, a rebuild-equals-live test, or a
    reviewer who already knew the check-then-act pattern.
  - About 12–14 plausibly no. They need two or more replicas, deletes and trashes delivered in some
    order, retention windows passing, or another device's temporary or keep files arriving. **Nearly
    all of the real data losses are in this group.**
- **It caught its own fixes regressing**: `58adcd4d` and `59101a91` were timing changes that broke
  convergence or lost a copy before merge.

Against that:

- **The CI-sized run (10 seeds × 250 steps) has found one production bug in its life, a cosmetic
  one.** Every data loss since mid-November came from 400-step runs over hundreds of fresh seeds.
- **Random search finds narrow windows badly.** #107 appeared in about one seed in several hundred,
  and 800 fresh seeds did not reproduce #98. Once the window was a targeted fault operation
  (`DELIVERY_MID_REMOVAL`), 24 of 100 seeds hit it.
- **About a third of the sim-only commits correct the harness** (about 20: #72, #76–#79, #120,
  `c6eccea1`, …). About a quarter of the findings are cosmetic. Any new operation or weight re-deals
  every seed, so quoted seeds stop replaying.
- **The long run was used as an inner loop**: 240 runs in 40 days, 147 on one day. That is where
  most of the pain comes from.

**Verdict.** For a document manager that deletes, moves and purges files on several devices synced
by tools it does not control, a deterministic multi-replica simulation is proportionate, not
overkill. Its returns are concentrated in long runs over fresh seeds and in targeted fault
operations, not in the CI-sized run.

## 3. Question 2: how can it be made faster?

Ranked by expected gain against effort. "Wall" is time to a result; "CPU" is the cost per seed.

| # | Change | Expected gain | Effort and cost | Evidence |
|---|---|---|---|---|
| 1 | **Fan `simulation.yml` out over a matrix** of N jobs, each a block of seeds. Collect the results in one summary job. | 60 seeds: from ~13 min to ~5 min wall with 6 jobs. Or ~300 seeds (6 × 50) in ~10 min. | Small: YAML plus `first_seed` per job. The repository is public, so standard runners are free. Each job repeats the ~3.3 min setup. | 14.8 s per seed on 2 forks; compile step 181–260 s |
| 2 | **Time budget per shard instead of a seed count**: run seeds until a deadline and report how many ran | No more timed-out runs (12 of the 78 failed runs) and no seed cap (`MAX_SEED_STEPS`). A run always yields a result. | Small: `LibrarySimulationShard` and the seed script | Run history |
| 3 | **Run the long run once per branch, after its last core change**, not per commit or per fix attempt. Use a replay or targeted test while iterating on a finding. | Large in total compute: 240 runs on 121 commits | None (a rule) | Run history |
| 4 | **Local runs: 8 forks on an otherwise idle machine.** Deal seeds from a shared queue, or over 16 shard classes. | 10–25% on small runs (shard imbalance); 1.7× when contention halves | Small to medium, test infrastructure | 94 s against 163 s for the same 32 seeds; 6 against 8 forks |
| 5 | **Performance work in the code under test**, each on its own branch under AGENTS.md's refactor rules | Roughly 20–40% of sim CPU, overlapping (an estimate from the profile, not a prototype). It also speeds up devices: battery, large libraries. | High: the stability rules (a long run before and after, mutation score); `core.index`/`core.app`/`core.journal` | See below |
| 6 | `quiesceEvery=80` for a fast tier only. The deep tier keeps 40. | −14.5% CPU | Trivial (a property) | Measured |
| 7 | Gradle build cache for the compile step on `develop` runs, or a compile job whose outputs the matrix jobs reuse | ~1–1.5 min per job | Medium; branch runs miss the cache by nature | 21 of 21 tasks executed |
| — | Not worth it | | | |
|  | Coroutines debug mode off | −3.6% | | Within noise |
|  | Bigger heap or another GC | ~2% | | 150 MB peak; ~2% in GC pauses |
|  | AOT cache | 0 | | Did not apply under Gradle |
|  | Faster hashing or PDF | ≤3% | | SHA-256 3%; PDF ~0 |
|  | Real I/O to in-memory | n/a | | Already in memory, with virtual time |
|  | Cheaper invariant checks | ≤2.5% | | The checks per step are 2.5% in all; the rebuild oracle (10.5%) is the one expensive check, and it is the point |

Item 5 in detail, each a separate behaviour-neutral change with its own measurement:

- **The periodic metadata reconcile.** Ninety-six full reconcile passes a virtual day per replica,
  each reading every source (`allSources`) and classifying every path, even when nothing changed.
  Fixes: a cheap "nothing changed since the last pass" check, a fingerprint of the listing, before
  the full pass; or a `SessionDeps`-injectable interval. The virtual day is 14% of CPU and the
  reconcile pass 11% inclusive. The check is in since 2026-12-23
  (`MetadataAccumulator.reconcileIfChanged`); its effect on a seed is not measured.
- **SQLite statement preparation**, about 8% of CPU. The reconcile pass and the OCR sidecar
  reconcile issue many small queries. Batch them, or read once per pass.
- **Path classification** (11%) and **journal decode** (8%). `JournalPathMemo` is the precedent: it
  took a seed from 641 to 284 CPU samples on 2026-11-29.

## 4. Question 3: can something else replace it, and be faster?

Each option, judged against the bugs the simulation actually found.

| Option | Would catch | Would miss | Verdict |
|---|---|---|---|
| **Property or model-based tests of the pure parts** (fold, OR-set, HLC, LWW) with kotest-property | Merge or fold order bugs | Everything the simulation found: none of its ~40 findings was a pure fold or merge bug | Already done (`FoldConvergencePropertyTest`, `HlcOrderPropertyTest`, `HlcAllocatorPropertyTest`, `CanonicalEventPropertyTest`, `DocumentLifecycleSequenceTest`). Keep. It replaces nothing. |
| **A formal model of the sync and retention protocol** (TLA+ or a small model checker) | Design-level ordering bugs, if the model includes the sync tool, deletes delivered last, and the restore, purge and keep windows: the class of #71, #87, `44411dac`, `7d6bc778` | Implementation check-then-act windows (#107, `cebf42b5`, `dccb8d21`), crash points between two databases, everything Room and the rescans do. The spec drifts from the code. | Optional and narrow: a model of trash, keep, purge and restore across devices could pay off if that class keeps recurring. Not a replacement. |
| **Deterministic simulation on an in-memory file system with virtual time** | — | — | This is what exists. Speed-ups are in section 3. |
| **Targeted example tests of known interleavings** | Regressions of each known bug, in milliseconds | Anything new | Turn every finding into one where the simulation's own fault hooks make it cheap. About 24 of the 40 qualify. Unlike quoted seeds, these never rot. |
| **A regression corpus of past failing seeds** | Little: a seed replays only on the commit it was found on, since any new operation or weight re-deals every seed | Nearly everything after the next generator change | Not as seeds. It is worth it as recorded step lists, once a trace can be replayed as a script (with shrinking, below). |
| **Coverage-guided or swarm selection** | More of the rare states per CPU-minute. Swarm testing (each seed enables a random subset of operation kinds and weights) is cheap and known to find more bugs than one fixed weighting. Coverage-guided steers seeds towards rare (operation, outcome) pairs. | Nothing it covers today, if the full mix stays in the corpus | Recommended, swarm first. The `DELIVERY_MID_REMOVAL` change took one window from about 1 in 500 seeds to 24 in 100, which shows how much the operation mix matters. |
| **Shrinking failing traces** to a minimal step list (delta debugging over recorded, replayable steps) | Nothing new | — | Recommended for actionability: 400 steps over 3 replicas are hard to read, and a third of the sim-only fixes were harness triage. Needs a "replay these planned steps" mode; medium-to-high effort. |

Nothing on the list replaces the simulation for the bugs that matter most. The cheaper techniques
are complements: example tests for regression, property tests for pure logic, and swarm and
targeted faults to make each seed find more.

## 5. Question 4: what else?

- **Two tiers, stated as such.**
  - *PR tier*: the current CI job (10 × 250). It never holds up a PR, and its job is a smoke test
    (the harness runs; gross regressions). It could take 3–4× the seeds over a small matrix
    without delaying any PR.
  - *Deep tier*: the matrix long run (items 1 and 2), once per branch that touches the session,
    index, journal, file system or sync code.
- **Make "done" a stated confidence, not "passes".** A bug that one seed in k triggers escapes N
  fresh seeds with probability (1 − 1/k)^N:
  - N = 300 misses a 1-in-100 bug 5% of the time, and a 1-in-500 bug 55% of the time.
  - N = 500 misses a 1-in-500 bug 37% of the time.

  So "the long simulation passes" is a sample, not a proof. Stating the budget ("N fresh seeds ×
  400 steps, once, on the branch's final core commit") makes it honest, and caps it.
- **A time budget instead of a seed count** (item 2): CI runners vary by almost 2×, so a seed count
  either wastes runner time or times out.
- **Running only the operations a diff touches**: low value. Every operation goes through the same
  session, index and journal, and the bugs were interactions. Biasing the swarm's weights towards
  the touched operations would be the safe form of it.
- **Caching or reusing library fixtures** (start at step 200 from a saved world, or fork a world
  into several continuations): not feasible cheaply. The world includes live coroutines, Room
  connections and a virtual scheduler, none of which can be cloned. Cost grows only 2.3× over a
  seed, so the prefix is not where the time goes.
- **More actionable failures, fewer reruns**:
  - Fingerprint each failure (invariant plus operation kinds in the last steps), so a run reports
    distinct findings rather than N seeds.
  - Shrink (above).
  - Print the failing step's `quiesce` number, so a replay can stop there with `-Dnpn.sim.steps`.
  - Keep artifacts longer than 5 days for failed runs. The only failure detail is in the artifact,
    and most failed runs' messages are gone already.
- **Faster to a result, not just cheaper**: 8 forks locally, with nothing else heavy running, is
  1.7× faster than the same run under contention. A fork count that does not divide 8 is a trap.
- **The yield of the long run decays as the generator stabilizes.** Measure it by recording, per
  long run, how many distinct new findings it produced. If that goes to zero for weeks, it is time
  for swarm or new operations, not for more seeds.

### Proposed changes to AGENTS.md and `simulation.yml` (adopted, except a scheduled run)

- "Done": replace "the long simulation passes with `KnownIssues` empty" with "N fresh seeds × 400
  steps pass once on the branch's last commit touching core.app/index/journal/fs/sync, with
  `KnownIssues` empty". Suggested N is 300 (5% miss rate for a 1-in-100 bug). "While iterating on
  a finding, replay its seed or a targeted test, never the long run."
- `simulation.yml`: a seed-block matrix and a time budget; artifacts for failed runs kept longer.
  Whether to also allow a scheduled run on `develop` (now forbidden) is a separate choice. A nightly
  run on fresh seeds would replace most per-branch runs for small changes.
- The refactor rules for `core.app`/`core.index`/`core.journal` stay as they are. The performance
  work in item 5 must follow them.

## 6. Recommendations, ranked

| Rank | Recommendation | Gain | Cost |
|---|---|---|---|
| 1 | Run the long run once per branch at the end; iterate on findings with replays and targeted tests | Most of the 53.5 runner-hours per 40 days, and the waiting | A rule change |
| 2 | Matrix fan-out of `simulation.yml` by seed block | ~2.5× faster wall for the same seeds, or ~5× the seeds in the same time | ~1 hour of YAML |
| 3 | Time-budgeted shards | No timed-out runs (15% of failed runs) | Small test change |
| 4 | "Done" as an explicit seed budget with its confidence | Bounds cost, makes the guarantee honest | A rule change |
| 5 | Swarm testing in `SimGenerator` | More distinct states per CPU-minute (not measured here) | Small to medium |
| 6 | Local: 8 forks on an idle machine; deal seeds from a queue or 16 shard classes | 10–25% (imbalance), 1.7× (contention) | Small to medium |
| 7 | Performance work in the code under test (periodic reconcile fast path, fewer and batched queries in the reconcile pass and OCR sidecar reconcile, path classification) | ~20–40% CPU per seed, and a device benefit | High, under the stability rules |
| 8 | Shrinking and failure fingerprinting | Fewer reruns, faster triage | Medium to high |
| 9 | `quiesceEvery=80` for a fast tier | −14.5% CPU | Trivial |
| — | Coroutine debug, GC, heap, AOT cache, hashing | ≤4% each, or none | Don't |

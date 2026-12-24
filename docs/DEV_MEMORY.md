# Development memory: where it goes and how to run more in parallel

Measured on 2026-11-29 on the development laptop, in the worktree `investigate/dev-memory` at
`89b76b96`. Every number below comes from that machine unless it says otherwise. Raw sampler logs,
GC logs and the scripts that produced them were in the session's scratchpad, not in the repository.

## Short answers

1. **What limits us.** The cause is not one technology. It is how many JVMs run at once and how long they
   stay. A JVM pays 0.8–1.2 GB outside its heap per daemon (metaspace, JIT code cache, GC
   structures, malloc), and 0.2–0.4 GB per test JVM. The heap then grows to whatever its `-Xmx`
   allows and is kept for 5–15 minutes after the build ends. One heavy build here costs 7–11 GB:
   - the Gradle daemon running AGP, lint, R8 and detekt;
   - the Kotlin compiler daemon;
   - four test JVMs.

   The OOM kills come from multiplying that, not from any one build:
   - 34 of 38 worktrees predate the build-slot queue and the fork cap;
   - three incompatible daemon configurations live side by side;
   - idle daemons keep gigabytes after their slot is freed;
   - the 16 GB swapfile was full in each of the five OOM kills whose dump I read.

   By component, for a heavy build:
   - JVM overhead and GC headroom: about half;
   - Android tooling (AGP, lint, D8 and R8) and detekt's Kotlin Analysis API, both inside the
     Gradle daemon: about a quarter;
   - the Kotlin compiler: about a sixth;
   - Compose Multiplatform: little directly (a compiler plugin and resource tasks), though not
     measured apart from the Kotlin compiler. Running the app with hot reload holds about 1 GB
     resident plus 2 GB swapped.

   These are shares of the daemons' peak, the rest being Gradle itself; the test JVMs come on top
   (§3).
2. **A Rust core** would remove most of the test JVMs' 2.6–3.6 GB. It would keep the Gradle and
   Kotlin daemons: `composeApp` alone is 44k lines of Compose that still need the same Kotlin daemon,
   and Android still needs AGP, lint and R8. It would add `rustc` and cargo peaks (several GB while
   building), a cross-compile per Android ABI, and an FFI layer for every facet. Porting 48k lines of
   core plus 61k lines of tests and the simulation is months of work, and it puts the journal and
   index invariants at risk. As a fix for memory it is the wrong lever. The configuration changes
   below recover a comparable amount in a day.
3. **What to do**, ranked in the table under "Recommendations". The top three:
   1. Put one daemon configuration in `~/.gradle/gradle.properties`, which overrides every
      worktree, old branches included.
   2. Give builds a cgroup budget (a systemd slice) instead of relying only on counting slots, and
      stop an OOM kill from taking a whole agent session down.
   3. The repository changes (§5):
      - typed detekt two at a time;
      - the Kotlin daemon at 2 GB, including the daemon that buildSrc starts;
      - the Gradle daemon at 3 GB;
      - compact object headers;
      - four workers.

## 1. The machine

| | |
|---|---|
| RAM | 31.5 GB (30 GiB), 16 logical CPUs |
| Swap | `/swap/swapfile`, 16 GiB, the only swap device then (a second one of 16 GiB since, #9) |
| zswap | enabled, `compressor=zstd`, `max_pool_percent=25`, `accept_threshold_percent=90`, `shrinker_enabled=Y` (this kernel has no `zpool` parameter: zsmalloc only) |
| zswap now | pool 2.46 GB holding 7.49 GB of pages (3.0 : 1); 9.4 GB of swap in use, so about 1.9 GB of it is written back to disk |
| VM | `vm.swappiness=100`, `overcommit_memory=0`, THP `madvise`, MGLRU on; `Committed_AS` 54 GB against 46 GB of RAM plus swap |
| `/sys/kernel/debug/zswap` | not readable without root, so writeback and reject counters are unknown |
| systemd-oomd | active. It watches the user's service manager (`user@<uid>.service`) for memory pressure (kill above 50 % for 20 s). No cgroup has `ManagedOOMSwap=kill`, so a full swap is never its trigger. It has not killed anything in 30 days |
| cgroup limits | none: the agents' scopes, the slice above them and the user slice all have `MemoryMax=infinity` |
| Agent scopes | `OOMPolicy=stop`, `oom_score_adj=800` |

Memory not used by builds, at the time of measuring:
- The browser: 3.1 GB resident plus 2.3 GB swapped.
- The coding agents and their tooling: about 2.4 GB.
- `mise hot` in the main checkout (two Gradle daemons, the app and its devtools): 1.0 GB resident
  plus 2.2 GB swapped.

### How the OOM kills happen

`journalctl -k` holds 38 kernel OOM kills since 2026-10-06, 16 of them on 2026-11-22. I read the
kernel's task dump for five of them (11-24 twice, 11-26, 11-27, 11-28). They share a pattern:

- **The swap was full every time**: `Free swap` was 100–224 kB of 16 GiB. These were global
  kernel OOMs (`constraint=CONSTRAINT_NONE`). The killer runs once RAM and the swapfile are both
  exhausted.
- Java held 15–19 GB resident plus 3–5 GB swapped, spread over 9–25 JVMs:
  - one or two JVMs of 3.6–7.8 GB: Gradle daemons that had run lint or typed detekt with no
    metaspace cap, and Kotlin daemons;
  - eight to thirteen JVMs of 0.45–0.9 GB: test workers. Old branches fork up to eight of them,
    with the cores/2 rule capped at 8.
- The browser held 1–3.5 GB resident and 1.8–3.4 GB swapped. The agents themselves held 1–3 GB.
- **The victim** was always a `java` of 4–8 GB anonymous RSS inside an agent's scope,
  because agents run at `oom_score_adj=800`. systemd then logged `Failed with result 'oom-kill'`
  and, under `OOMPolicy=stop`, **stopped the whole scope**. That ends the agent session and every
  process it forked, including Gradle and Kotlin daemons that other worktrees' builds were
  connected to: a daemon lives in the cgroup of whichever agent first started it.

So zswap does its job, compressing cold pages at about 3 : 1. But **zswap does not add capacity**:
every page it holds still occupies a slot in the swapfile. The ceiling is 30 GiB of RAM plus 16 GiB
of swap, whatever the compression ratio. Once anonymous memory passes that, nothing intervenes
before the kernel's OOM killer:
- oomd only acts on pressure, and builds rarely stall long enough to trip it;
- no cgroup limits anything.

## 2. What each process type uses

Method:
- A one-second sampler recorded the RSS and swap of every JVM.
- `-Xlog:gc` on the Gradle and Kotlin daemons gave the heap before and after each GC, so the real
  live set.
- `-XX:NativeMemoryTracking=summary` with `jcmd VM.native_memory` split the native side.
- Each run used fresh daemons of this worktree's own, made unique by those flags, so no other
  agent's daemon was touched or reused.

### Baseline: the configuration on `develop` as it stands

| Build | Wall time | Gradle daemon | Kotlin daemon | Test JVMs |
|---|---|---|---|---|
| `:core:desktopTest --tests OrSetTest`, compile from the build cache | 14 s | 0.8 GB | not started | 1 × ~0.1 GB |
| `:core:desktopTest --tests 'dev.npn.core.journal.*' --rerun-tasks --no-build-cache` | 51 s | 1.6 GB | 2.8 GB | 4 × 0.12 GB |
| core + composeApp from scratch, one viewmodel test class | 69 s | 1.5 GB (live 0.4) | 3.1 GB (live ≤ 1.0, heap 2.1 committed) | 1 × 0.5 GB |
| `:core:desktopTest`, the whole suite | 51–54 s | 2.2 GB | (idle, 2.1 GB) | 4 × 0.64–0.91 GB |
| `detektTyped`, the typed tasks only, fresh daemon | 41 s | **4.9–5.6 GB**: the 4 GB heap full, two full GCs | (idle) | – |
| `:androidApp:assembleDebug --rerun-tasks --no-build-cache` | 85 s | 4.9 GB (live 2.8) | 2.7 GB | – |
| `:androidApp:lintDebug` (lint analysis rerun) | 87–93 s | 3.9–5.0 GB (live 2.2–2.4) | (idle) | – |
| `minifyReleaseWithR8` rerun | 75 s | 3.8 GB (live 2.3) | – | – |

Where the resident memory goes inside the daemons (NMT plus RSS):
- **Gradle daemon after lint**: 5.0 GB resident. Heap 3.2 GB committed, metaspace 256 MB, code
  cache 181 MB, GC structures 129 MB, symbols 56 MB, and about 1.1 GB that NMT does not track.
  That is malloc arena fragmentation and freed native memory not yet returned. After compile-only
  builds the same daemon was 1.5 GB: heap 0.6 GB, about 0.6 GB tracked native and 0.3 GB
  untracked.
- **Kotlin daemon**: 3.1 GB resident with a 2.3 GB committed heap; code cache 235 MB, GC 112 MB,
  metaspace 107 MB. It runs ParallelGC, which KGP adds by default. That collector never shrinks
  the heap while idle: the daemon holds its peak until it exits, 15 minutes after its last compile.
- **Test JVM**: 512 MB heap, 0.64–0.91 GB resident. Trying `-XX:+UseSerialGC` and compact object
  headers on them changed nothing beyond noise (0.66–0.82 GB, same wall time), so the test JVMs
  are not a configuration lever. Their count is.

### Findings that change the numbers

- **Typed detekt is the single largest consumer.** Its eleven per-compilation tasks run in parallel
  inside the Gradle daemon. Each holds a Kotlin Analysis API session over a whole compilation's
  classpath, and the detekt maintainers expect Analysis API runs to use more memory
  ([detekt#8116](https://github.com/detekt/detekt/issues/8116)). Together they fill a 4 GB heap.
  This also explains the 5–8 GB Gradle daemons in the OOM dumps.

  | typed detekt tasks at once | wall time | Gradle daemon peak | live after GC |
  |---|---|---|---|
  | 11 (today) | 41 s | 4.9 GB, heap full | 4.1 GB (full GCs) |
  | 2 | 47 s | 3.4–3.8 GB | 2.0–2.5 GB |
  | 1 | 64 s | 3.2 GB | 1.5 GB |

- **The Kotlin daemon's heap is set by whoever starts it.** `kotlin.daemon.jvmargs=-Xmx3072M` in the
  root `gradle.properties` works for the main build. But buildSrc is a build of its own and does
  not read that file ([KT-76716](https://youtrack.jetbrains.com/issue/KT-76716)). When buildSrc
  recompiles, the Kotlin daemon it starts inherits the Gradle daemon's `-Xmx4096M` and
  `MaxMetaspaceSize`. Every later compile then reuses that daemon, because one with more memory
  than requested counts as compatible.

  Verified: forcing a buildSrc recompile without `buildSrc/gradle.properties` gave a Kotlin daemon
  with the Gradle daemon's heap; with the file it got the configured one. buildSrc recompiles on
  every branch that touches it, on any `--rerun-tasks`, and in any worktree without a cache hit.
  In practice the Kotlin daemon was therefore often 4 GB, not 3 GB.
- **The Kotlin daemon needs much less than it is given.** Compiling core, composeApp desktop and
  composeApp Android, each with `--rerun`:

  | Kotlin daemon | wall time | peak RSS | live after full GC |
  |---|---|---|---|
  | `-Xmx4096M` | 42 s | 3.54 GB | 841 MB |
  | `-Xmx2048M` | 47 s | 2.72 GB | 925 MB |
  | `-Xmx2048M -XX:+UseCompactObjectHeaders` | 42 s | 2.70 GB | 758 MB |
  | `-Xmx1536M -XX:+UseCompactObjectHeaders` | 44 s | 2.17 GB | 818 MB, the heap at its ceiling |

  Compact object headers (JEP 519, a product flag in JDK 25) cut the live set by about 18 %,
  close to JEP 519's reported 22 % for SPECjbb. At 1.5 GB the heap is pinned at its limit, so
  2 GB is the floor. Compiling everything from scratch at 2 GB still peaked at 3.0 GB resident:
  about 1 GB of that daemon is never heap.
- **The Gradle daemon heap: 3 GB is enough once detekt is capped.**
  - With 3 GB and compact headers:
    - typed detekt: 46 s, 3.8 GB;
    - lint: 92 s, 3.8 GB;
    - R8 rerun: 76 s, 3.4 GB, against 75 s and 3.8 GB at 4 GB;
    - a release build from scratch hit the 3 GB ceiling twice (two full GCs) and still finished,
      in 107 s.
  - G1 grows into whatever heap it is allowed, so a lower `-Xmx` mostly lowers the worst case rather than the
    typical one.
  - AGP sizes lint's in-process concurrency from the heap: 0.75 × heap ÷ 512 MB, so 4 tasks at 3 GB.
- **Fewer workers cost no time here.** A cold `assembleDebug` with `--max-workers=4` ran in 56 s,
  against 66 s with 16. The Gradle and Kotlin daemons peaked 0.9 GB lower: 3.35 + 2.01 GB against
  3.81 + 2.45 GB. That is a single pair of runs and wall times vary by ±15 % between runs, so read
  it as "not slower", not "faster".
- **`MALLOC_ARENA_MAX=2`** shrank the untracked native gap of the Gradle daemon, but the effect on
  RSS was small: lint 3.90 → 3.82 GB, and detekt within noise. It is not worth a change.
- **Proposed configuration, end to end:** `detektTyped --rerun-tasks`, which compiles every module
  and then runs every typed task, took 82 s. Gradle daemon 3.96 GB, Kotlin daemon 3.04 GB. In the
  same kind of run before the change, typed detekt alone took the Gradle daemon to 5.6 GB with a
  4 GB Kotlin daemon beside it.
- **Idle daemons give nothing back.** After typed detekt, a Gradle daemon sat idle at 2.9 GB.
  - `G1PeriodicGCInterval=300000` fired only at 600 s of uptime: G1 checks at that interval
    whether five minutes have passed without a GC.
  - Even then it was a concurrent cycle that left the heap at 1.79 GB committed with 1.0 GB live,
    and the RSS stayed at 2.91 GB. The free share (43 %) was under G1's default
    `MaxHeapFreeRatio` of 70 %, so nothing was uncommitted.
  - The Kotlin daemon (ParallelGC) gives nothing back until it exits either.
  - With the 15-minute idle timeout, a finished build's daemons hold their peak for longer than the
    build ran. A build slot bounds builds at once, not this memory.

  An untested next step is `-XX:-G1PeriodicGCInvokesConcurrent -XX:MaxHeapFreeRatio=30` on the
  Gradle daemon, which makes the periodic GC a full GC that uncommits down to the live set plus
  30 % (JEP 346). Measure it before adopting it. A shorter idle timeout is the blunt alternative.

### Daemons across worktrees

- A Gradle daemon serves one build at a time. It is reused only by a client with the same Gradle
  version, Java home and JVM arguments. The 38 checkouts hold three different `org.gradle.jvmargs`:
  - 17 with the original `-Xmx4096M -Dfile.encoding=UTF-8`;
  - 17 that add the metaspace cap and periodic GC;
  - 4 with today's line.

  So there are three daemon pools that can never reuse each other's idle daemons.
- 34 of the 38 worktrees predate `gradle/build-slot.sh`: their builds never queue. Their
  `core/build.gradle.kts` forks up to `cores / 2 = 8` test JVMs, and their Kotlin daemons get no
  `autoshutdownIdleSeconds`.
- One Kotlin daemon serves several Gradle daemons at once when the compiler classpath matches and
  its memory is at least what is asked for. Every worktree on Kotlin 2.4.21 can share one.
- **The local build cache is already shared** (`~/.gradle/caches/build-cache-1`). A fresh worktree
  took core's KSP and Kotlin compile `FROM-CACHE`, and no Kotlin daemon started at all. A cache
  hit saves the time and the 2.7–3.5 GB Kotlin daemon.

## 3. Where the memory goes, and the language question

One heavy local verification, roughly what the pre-push hook plus `detektTyped` plus an Android build
cost on `develop` today:

| Part | Peak resident | What it is |
|---|---|---|
| JVM fixed overhead | ~3 GB | non-heap of two daemons (0.8–1.2 GB each) plus 0.2–0.4 GB per test JVM |
| GC headroom | ~2–3 GB | committed heap above the live set, which G1 and ParallelGC keep while it is allowed |
| Gradle itself | ~0.4 GB live | configuration, task graph, configuration cache |
| AGP: lint, D8, R8, resources | ~1.5–2.4 GB live | in the Gradle daemon |
| detekt's Analysis API | ~1–4 GB live | in the Gradle daemon; 4 GB when unbounded |
| Kotlin compiler (K2, KSP, Compose plugin) | ~0.8–1.3 GB live | in the Kotlin daemon |
| Tests | ~1.5 GB live in 4 × 512 MB heaps | plus their JVM overhead, counted above |

Some of this is JVM. The fixed overhead and the GC habit of keeping committed heap are inherent to
running long-lived JVM daemons. Kotlin (the compiler and the Analysis API that detekt reuses), Gradle
and the Android tools bring the live data. Compose Multiplatform itself is a small share: a compiler
plugin inside the Kotlin daemon, resource-generation tasks, and the hot-reload app when someone runs
it.

**A Rust core, honestly:**
- **What it removes:**
  - most of core's test cost: Rust test binaries run in tens of MB, not four 0.65–0.9 GB JVMs;
  - core's share of the Kotlin daemon's work.
- **What it keeps:**
  - the Gradle daemon with AGP, lint, R8 and detekt;
  - a Kotlin daemon for `composeApp`, 44k lines with the Compose plugin. Core alone already took
    that daemon to 2.8 GB, so composeApp keeps it at about the same size;
  - composeApp's test JVMs;
  - Android packaging.
- **What it adds:**
  - cargo and `rustc` peaks: several hundred MB per crate in parallel, and GB-sized for the
    biggest crates and at link time;
  - a cross-compile for each Android ABI (the project already does this for rclone);
  - UniFFI or JNI bindings for every facet;
  - a `target/` directory of several GB in each of 38 worktrees.
- **Net memory:** perhaps 2–3 GB less at the peak of a core test run, partly paid back during
  compiles.
- **Cost:**
  - 48k lines of core and 61k lines of tests and the simulation;
  - replacing PDFBox (two variants), Room and SQLite (with their migration and schema tests),
    ktor and Jakarta Mail;
  - the coroutines and Flow facade the UI consumes;
  - and re-establishing every journal and index invariant.

  Months of work, with real regression risk in the packages AGENTS.md asks to keep stable.
- **The alternatives keep the language:** the configuration below takes about 3 GB off one heavy
  build, and the machine settings bound everything. Change the language for product reasons if
  ever, not for build memory.

## 4. Recommendations

Gains are per heavy build, or per daemon that stays alive. "Repo" changes reach a worktree only once
its branch is rebased onto them. "Machine" changes apply to every worktree at once.

| # | Change | Where | Expected gain | Effort | Risk |
|---|---|---|---|---|---|
| 1 | One daemon configuration for every worktree in `~/.gradle/gradle.properties`, which overrides each project's file, buildSrc included (block below) | machine | Old branches drop from 4 GB plus uncapped daemons to the new sizes. Three daemon pools become one, so idle daemons get reused. Old branches' test forks are capped at 4 by `workers.max`. Likely the biggest single gain: 3–5 GB per concurrent old-branch build | 5 min | low. It also applies to other Gradle projects on this machine; give them their own `org.gradle.jvmargs` if they need more |
| 2 | Bound builds with a cgroup instead of only counting them: a `npn-gradle.slice` with `MemoryHigh`/`MemoryMax`, and `NPN_GRADLE_SLICE=npn-gradle.slice` (§5, opt-in) | machine + repo | Builds (daemons and test JVMs included) can never take the desktop, browser or agents down. Past `MemoryHigh` the kernel reclaims and slows them, past `MemoryMax` it kills inside the slice. Keep the default two slots: three heavy builds (7–11 GB each) do not fit in 19 GB | 15 min | low to medium: a build may be killed inside the slice when the budget is too small; tune it. A daemon started outside the slice keeps serving builds there until it stops, so the bound is complete only once every worktree has this change (#8) |
| 3 | Stop one OOM kill from ending a whole agent session: `OOMPolicy=continue` on the agent scopes (in the agent tool's settings, or a drop-in for the scopes' name prefix, `<prefix>-.scope.d/`, which applies to transient scopes: verified) | machine | An OOM costs one build, not the agent plus the daemons other agents share | 10 min | low |
| 4 | Cap typed detekt at two tasks at once (§5) | repo | −1.5 to −2 GB at the peak of `detektTyped` and `check`. Removes the full-heap case behind the 5–8 GB daemons | done | low; +6 s |
| 5 | Kotlin daemon `-Xmx2048M -XX:+UseCompactObjectHeaders`, repeated in `buildSrc/gradle.properties` (§5) | repo | −0.8 GB per live Kotlin daemon (3.5 → 2.7 GB), and no more 4 GB daemon from buildSrc. The 4 GB baseline is the daemon buildSrc usually started; against `develop`'s configured 3 GB, which was not measured, the gain is smaller | done | low; a much larger module would need it raised (KGP says so when it runs out) |
| 6 | Gradle daemon `-Xmx3072M -XX:+UseCompactObjectHeaders` (§5) | repo | −0.4 to −1.5 GB worst case per daemon | done | low to medium: an R8 build from scratch runs full GCs at 3 GB but no slower |
| 7 | `org.gradle.workers.max=4` (§5) | repo | −0.9 GB on a cold Android build; also caps test forks | done | low; measured not slower once. CI has 4 vCPUs anyway |
| 8 | Rebase the active worktrees onto `develop`, and remove the stale ones (38 worktrees, 34 without the queue) | machine habit | Every build queues and gets the caps. Fewer daemon configurations | 30 min | none |
| 9 | Grow the swapfile from 16 to 32 GiB, and keep zswap as it is | machine | Moves the hard OOM ceiling from 46 to 62 GiB. Idle daemons, browser tabs and agents swap out well and compress about 3 : 1 | 10 min | low with #2 in place. Without #2, more swap means a slow machine before the kill instead of a quick kill |
| 10 | A remote build cache that CI populates from `develop` | infra + repo | Measured on 2026-12-24 and not worth it with one development machine: the local cache already holds what it would supply (below) | 0.5–1 day | a poisoned entry reaches every build |
| 11 | Leave whole-suite and typed verification to CI. Locally run `--tests` for the classes changed. The pre-push hook's whole desktop suites (four test JVMs, about 3 GB each run) could become opt-in when an agent pushes | repo policy | 3 GB per push that skips it | small | lower local coverage before push; CI's required `build` job still gates |
| 12 | Make an idle daemon actually shrink: `-XX:-G1PeriodicGCInvokesConcurrent -XX:MaxHeapFreeRatio=30`, or idle timeouts of 5–10 minutes | repo/machine | Up to ~1–2 GB per idle Gradle daemon (today's periodic GC returned nothing) | measure first | low; a full GC every 5–10 minutes on an idle daemon |

Applied on the measured machine on 2026-11-29: #1, #2 (the slice and `NPN_GRADLE_SLICE`), #3 (a
prefix drop-in), #8 (23 worktrees of merged or closed PRs removed; the rest still need a rebase) and #9 (a second 16 GiB swapfile). #4–#7 are this branch.

Measured or reasoned, but not recommended:
- **A remote build cache filled from `develop`** (#10; measured on 2026-12-24 at `400cecdc3`).
  - A full cache is worth a lot: one core test class plus composeApp's desktop test compile took
    111 s with an empty cache and 9 s with a full one served from localhost; `assembleDebug`
    without rclone took 120 s and 7 s.
  - The machine's own cache is already that full. The first build of a new worktree took 12 s with
    every Kotlin compile `FROM-CACHE`, and so did the desktop compiles of the four `develop` pushes
    before it, back to 11 December. `assembleDebug` at three of the five missed at most
    `androidApp`'s own small compile (16–47 s). Branches are built here before they merge
    fast-forward, so `develop`'s tip has usually been compiled here first.
  - It does little for branches: CI's pull requests start from the cache `develop` wrote, and eight
    of the nine runs checked took 0–2 of their 56 Kotlin and KSP compiles from it. A change in `core`
    recompiles what depends on it, and one in `buildSrc` or its plugins changes every key.
  - The keys would match. A simulated CI build (Temurin, its own Gradle home, another path) got this
    machine's keys for every task, except composeApp's when `npn.drive.clientId` and
    `npn.drive.clientSecret` are set in `~/.gradle/gradle.properties`: `generateBuildInfo` compiles
    them in.
  - Worth another look with a second development machine or contributor.
- **`MALLOC_ARENA_MAX=2`** for the daemons: 0.1–0.2 GB measured, not worth a change.
- **Test-JVM GC flags** (SerialGC, compact headers): within noise.
- **Kotlin in-process compilation** (`kotlin.compiler.execution.strategy=in-process`): saves one
  JVM's overhead, about 0.9 GB. But each Gradle daemon then carries its own compiler, and the
  daemon shared across worktrees is lost. With several builds at once that is worse. Not measured.
- **The configuration cache**: already on, and it saves configuration time rather than memory.
- **Splitting `core`**: the Kotlin daemon's peak follows the largest compilations. Smaller modules
  help incremental time and cache hits more than peak memory, and the workers cap keeps the
  parallel compiles bounded.
- **earlyoom**: redundant once builds sit in a limited slice. systemd-oomd can stay as it is: at
  the time of writing `oomctl` monitored only two terminal scopes, not the slice. Were it to watch
  the user's service manager, a build throttled at `MemoryHigh` would add to that service's
  pressure, and oomd would kill the cgroup under it with the most reclaim, likely the build's scope.
- **zswap `max_pool_percent=25`** is sensible: a 7.5 GB pool holds about 22 GB of pages at the
  measured ratio. Raise it only if, read as root,
  `/sys/kernel/debug/zswap/pool_limit_hit` or `written_back_pages` show the pool is the
  bottleneck. Swappiness 100 suits zswap.

### Do GC'd heaps swap well?

- **Idle daemons: yes.** The hot-reload daemons in the main checkout sit at 0.3 GB resident and
  0.5–0.8 GB swapped, and zstd compresses heap pages about 3 : 1 overall here.
- **Active heaps: no.** A young GC only touches young regions, but G1's concurrent mark and every
  full GC touch every live object, so a swapped-out live set comes back in during a build.
- The periodic GC on an idle daemon does that every five to ten minutes until the daemon stops. That
  argues for short idle timeouts and small heaps rather than for counting on swap.
- Swap absorbs idle JVMs and the browser. It cannot carry an active build's working set.

### Machine settings

`~/.gradle/gradle.properties`, added to what is there. Gradle gives this file precedence over each
worktree's own, buildSrc's build included: verified, a buildSrc recompile without
`buildSrc/gradle.properties` started its Kotlin daemon with `-Xmx2048M`:

```properties
# One daemon configuration for every no-papers-needed worktree, whatever its branch: older branches
# carry larger heaps, no metaspace cap and up to eight test JVMs (docs/DEV_MEMORY.md).
org.gradle.jvmargs=-Xmx3072M -XX:+UseCompactObjectHeaders -XX:MaxMetaspaceSize=1536m -XX:G1PeriodicGCInterval=300000 -Dfile.encoding=UTF-8 -Dkotlin.daemon.options=autoshutdownIdleSeconds=900
kotlin.daemon.jvmargs=-Xmx2048M -XX:+UseCompactObjectHeaders
org.gradle.workers.max=4
```

`~/.config/systemd/user/npn-gradle.slice`. This sizing leaves about 12 GiB for the desktop,
browser and agents; change both numbers together:

```ini
[Unit]
Description=Gradle builds of every worktree (gradle/build-slot.sh, NPN_GRADLE_SLICE)

[Slice]
MemoryHigh=16G
MemoryMax=19G
```

Then run `systemctl --user daemon-reload` and export `NPN_GRADLE_SLICE=npn-gradle.slice` in the
environment that agents and shells start from (`~/.config/environment.d/` and `~/.profile`).
Daemons already running stay outside the slice and keep serving builds: `./gradlew --stop` stops
the Gradle daemons, and the Kotlin daemon stops 15 minutes after its last compile. Checkouts whose
`build-slot.sh` predates the slice start theirs outside it, and since #1 gives them the same
arguments, sliced builds reuse them; the bound holds fully once those branches are rebased.

A JDK 25 JVM sees the slice's limit as its memory: verified, `jcmd VM.info` reported the scope's
`memory_limit_in_bytes`. The explicit `-Xmx` values still apply.

Swap, once: a second swapfile beside the first, as `swapoff` on a busy machine needs the RAM to
take back everything swapped. `/swap` is a btrfs subvolume, which needs `mkswapfile` (no
copy-on-write, no compression):

```sh
sudo sh -c 'btrfs filesystem mkswapfile --size 16g /swap/swapfile2 && swapon /swap/swapfile2 && echo "/swap/swapfile2 none swap sw 0 0" >> /etc/fstab'
```

## 5. Repository changes

Branch `investigate/dev-memory` (PR #89) makes these changes:
- `gradle.properties`:
  - Kotlin daemon at 2 GB and Gradle daemon at 3 GB, both with compact object headers;
  - four workers.
- `buildSrc/gradle.properties`: repeats the Kotlin daemon line for buildSrc's own build, and
  `KotlinDaemonArgsTest` (`:buildSrc:test`) fails when the two lines differ.
- `npn.detekt`: a shared build service lets two typed detekt tasks run at once, and
  `-Pnpn.detekt.typedParallel` changes that.
- `gradle/build-slot.sh`: the opt-in `NPN_GRADLE_SLICE`. The script runs itself again in a
  transient scope of the slice (`OOMPolicy=continue`) before anything else, so the commands that
  skip the queue (`run`, `hotRun`, `--continuous`) start their daemons there too. When the user
  manager does not know the slice, the build runs unbounded, with a warning.
- `AGENTS.md` and `DEVELOPMENT.md`: the numbers updated.
- `.gitignore`: an exception so this report can be committed.

Checked locally:
- shellcheck;
- `spotlessCheck detekt checkLocalization checkFieldTypeBranches`;
- `:buildSrc:test :buildSrc:detekt`;
- `detektTyped --rerun-tasks`;
- a build through `NPN_GRADLE_SLICE`: the Gradle daemon started in a scope under the slice and
  reused the 2 GB Kotlin daemon, which an earlier build had started outside it.

CI passed on the PR.

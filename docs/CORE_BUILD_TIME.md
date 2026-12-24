# What a change in `core` costs to build, and whether to split the module

Measured on 2026-12-24 on the development laptop (16 threads, 30 GB, other worktrees building now and
then) at `400cecdc3`, Kotlin 2.5.0. No module was split.

## Short answers

1. A one-line change anywhere in `core` recompiles all of `core`: 9–10 s of a 10–13 s targeted test
   run. The size of the edited package makes no difference. Kotlin 2.5.0 compiles a multiplatform
   module non-incrementally whenever its common code changes.
2. Until Kotlin does better, splitting helps in proportion to the lines no longer recompiled. The
   leaves alone save about 3 s per edit. The 8 s needs `app` and `index` in modules of their own.
3. Kotlin's incremental compilation of common sources saves the same 8–9 s and moves no file. It is
   experimental, and up to 2.5.20-Beta1 it has bugs that break builds here. Once those are fixed, a
   split has under a second of compile time left to save per edit.

## Measurements

Wall time of `:core:desktopTest --tests <one class>` after one edit: median (min–max) of 5 rounds,
the packages interleaved, the build cache off, no time spent waiting for a build slot. "Body" changes
a function's body, "signature" adds a defaulted parameter.

| Edit | Today | Incremental, with the workaround |
|---|---|---|
| `mail` body | 10.5 s (10.0–25.2) | 2.7 s (2.1–3.1) |
| `mail` signature | 12.1 s (11.8–17.9) | 5.5 s (4.1–5.7) |
| `db` body | 11.3 s (10.8–18.8) | 2.3 s (2.2–2.4) |
| `db` signature | 13.2 s (11.8–45.7) | 5.1 s (4.7–6.2) |
| `index` body | 13.3 s (11.4–22.2) | 3.2 s (3.1–3.4) |
| `index` signature | 14.5 s (12.7–26.3) | 6.0 s (5.0–8.2) |
| `app` body | 11.8 s (10.7–34.6) | 2.8 s (2.4–8.0) |
| `app` signature | 12.7 s (11.6–18.3) | 4.8 s (3.5–11.6) |
| `util` body | 13.1 s (11.6–20.1) | 3.4 s (3.1–4.0) |
| `util` signature | 25.0 s (23.5–42.9) | 6.4 s (5.3–7.3) |
| a test only | 12.5 s (12.5–19.1) | 1.7 s (1.5–2.0) |

- The machine was 30–47 % busy (median per row) for the first column and 25–34 % for the second, so a
  little of the difference is load. The high maxima are other worktrees' builds.
- `composeApp` afterwards, one test class: 1–2 s, except after a signature it uses (`app`, `util`),
  14–15 s today and 2.4–2.6 s incrementally.
- `detektTyped` after a body edit: 16–21 s (`mail`), 17–27 s (`app`), 3 rounds. It compiles `core`
  for both targets and analyses both main compilations again; `composeApp`'s runs stay up to date.
- The whole suite without the simulation's seeds: 37 s. `app`'s tests are 47 % of the test time,
  `sim` 13 %, and every package a leaf module could take is small beside them (`sync` 7 %, `mail` 5 %).

`python3 docs/core-build-time-bench.py <out.jsonl> 5` from the repository's root repeats this;
`BENCH_ARGS` passes extra Gradle arguments and `--detekt` times `detektTyped` (needs `ANDROID_HOME`).
It edits sources and restores them when it ends.

## What a split would gain

Compile time fits 0.2 s plus 0.19 s per 1,000 lines (`core`: 49,031 lines in 9.6 s; `core-testing`:
573 lines in 0.3 s). Weighted by how often commits since 2026-10-15 touch each package (`app` 50 % of
them, `index` 29 %, `mail` 4 %, `einvoice` 1 %), one body edit then compiles for:

| Split | Compile per edit (estimate) |
|---|---|
| none | 9.6 s (measured) |
| `mail` | 8.6 s |
| `mail`, `sync` | 7.4 s |
| all leaves (`mail`; `sync`; `einvoice`+`xmp`; `update`+`diagnostics`+`security`) | 6.6 s |
| eight modules, `app` on its own | 1.7 s |

The eight: `util fs model work security update diagnostics`; `journal db`; `pdf pathrules index
rules`; `ai ocr history settings`; `mail`; `sync`; `xmp einvoice`; `app watch`.

What it costs:
- `app` uses some 85 `internal` declarations of other packages, among them `JournalCoordinator`,
  `DeleteAuthority` and `KeepStore`. Kotlin's `internal` ends at the module, so they would become
  public, and "new journal writes go through `JournalCoordinator`, enforced by visibility" would
  need another guard.
- The `app` and `index` tests and the simulation reach into nearly every package's internals.
- CI, the pre-push hook, mutation testing, the typed detekt map, `compileDeviceTests` and the
  schema check name `:core` or its paths.
- The large open pull requests change `app`, `index`, `fs` and `ai`.

## Incremental compilation of common sources

| Setup | Result here |
|---|---|
| 2.5.0, `kotlin.jvm.enableIncrementalCompilationOfCommonSources=true` | Correct output, but a false `EXPECT_ACTUAL_IR_MISMATCH` error in an unedited file (KT-90955) after a few edits, until a full recompile |
| The same plus `kotlin.internal.jvm.enableKmpClasspathMetadataForIncrementalCompilation=false` | No failure in 132 builds, warm-up included. Common code can see platform declarations, below |
| 2.5.20-Beta1, on by default | Correct output. `core`'s false error is gone, but one body edit in `core` gives `composeApp` the same kind of error (`TrashViewModel.selectTab`), twice out of two clean starts |
| 2.5.0, `kotlin.kmp.separateCompilation=true` | `core` does not compile: common code uses JVM-only API |

With the workaround an incremental build accepted a `commonMain` call to a `desktopMain` function,
which a clean build rejects, and picked a `desktopMain` overload over the common one without a word.
The property is not part of the compile task's cache key, so another worktree can take such a result
from the shared local build cache.

After a series of edits (a new Room query, an `expect` signature, new files), its classes matched a
clean build's except for three, each with a redundant store and load. An earlier run left eleven
different, `SavedView`'s serializer among them; those were not inspected.

KT-90955's fix (JetBrains/kotlin#9403) is in 2.5.20-Beta1, not in 2.5.0. The error left in Beta1 looks
like the gap that JetBrains/kotlin commit `cb4bd38415` (master, 2026-12-11) closes: references from
the platform module were not collected. Beta1 lacks that commit, and no build with it was tried here.

Next: on the first Kotlin release with that commit, run the benchmark without the workaround.

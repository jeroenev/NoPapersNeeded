# Library simulation

The library simulation (`LibrarySimulationTest1` to `LibrarySimulationTest8` in
`core/src/desktopTest/kotlin/dev/npn/core/sim/`, one test class per shard of the seeds) runs two to four replicas
of one library, each a real session (the same `openSession` and `start()` the apps use) over its own
in-memory folder and databases, with a file sync tool between the folders, all on one virtual clock,
driven by seeded generators of operations. After each step it checks the library's invariants. At
rest, it compares each replica's index with one rebuilt from that replica's files alone, and after a
full sync it checks that every replica shows the same library. A run is reproducible from its seed.

The bugs the session, journal, index and lifecycle code have had were interleavings: a rescan racing
a trash, a file replaced between a stat and a hash, a journal object arriving mid-operation, a settle
timer firing at the wrong moment. Sharing a library through a sync tool adds more of them: another
device's journal object, file move or conflict copy landing at any moment, in any order. The
simulation explores those schedules on purpose instead of pinning one per example test.

## Running it

```
# What CI runs (its simulation job): seeds 1..10, 250 steps each, about 35 s on a laptop.
./gradlew :core:desktopTest --tests 'dev.npn.core.sim.LibrarySimulationTest*'

# A long run: seeds 1..300, 400 steps each (or start elsewhere with -Dnpn.sim.firstSeed=), every
# failing seed reported rather than the first three of each shard.
./gradlew --max-workers=8 :core:desktopTest -Pnpn.test.forks=8 --tests 'dev.npn.core.sim.LibrarySimulationTest*' -Dnpn.sim.seeds=300 -Dnpn.sim.steps=400 -Dnpn.sim.maxReported=300

# Replay one seed (a failure prints this line with its seed and step count).
./gradlew :core:desktopTest --tests 'dev.npn.core.sim.LibrarySimulationTest*' -Dnpn.sim.seed=1234 -Dnpn.sim.steps=400
```

The seeds are dealt round-robin over eight test classes, `LibrarySimulationTest1` to
`LibrarySimulationTest8`, and `core/build.gradle.kts` lets `:core:desktopTest` run up to eight test
JVMs at once when asked (`-Pnpn.test.forks=8`, within `--max-workers`; an ordinary run takes half
the processors, at most four), so a long run takes about an eighth of the time on a machine with
the cores. Within a JVM the seeds run one after the other: a seed is one
single-threaded run, and seeds sharing a JVM slow each other down far more than they share the
machine (the JVM's own shared structures, from the coroutine library's debug ids to the stack walks
Room does on every connection it hands out). A replay of one seed is a run of that one seed, so it
always runs in `LibrarySimulationTest1`; the other classes report that no seed fell to them and
pass.

`core/build.gradle.kts` forwards `npn.sim.seed`, `npn.sim.seeds`, `npn.sim.firstSeed`,
`npn.sim.steps`, `npn.sim.traceDir`, `npn.sim.maxReported` (per shard), `npn.sim.budgetMinutes` and
`npn.sim.reportDir` (see "Long runs") to the test JVMs, given as
`-D` or `-P`. A replay needs only the seed and the step count, which decide everything else; a
failure's `Replay:` line names both, on the harness it was found with: a new operation or weight
draws other steps from the same seed, so a seed quoted from before one replays on that commit. A
changed value reruns the test task
instead of reusing its cached result. With `-Dnpn.sim.traceDir=<dir>`, every seed writes its whole
trace to `<dir>/seed-<n>.txt`, whether it fails or not. Each shard prints its seeds' real time, and
any step that took over a second.

### Profiling a seed

Before changing how often the simulation checks, or what a step does, to make it faster, profile
a seed: `-Pnpn.test.jfr=<dir>` (from the repository's root) records a Flight Recorder profile of
each test JVM there.

```
./gradlew :core:desktopTest --tests 'dev.npn.core.sim.LibrarySimulationTest*' -Dnpn.sim.seed=7 -Dnpn.sim.steps=400 -Pnpn.test.jfr=build/jfr
jfr view hot-methods build/jfr/<the largest recording>.jfr
```

The largest file is the shard that ran the seed. Mind what it shows: on 2026-11-29 (seed 7, 400
steps) most of the time was not the simulation's checks but the code under test. About 60% of the
samples in `dev.npn` code were path classification (`NpnPaths`, `JournalPaths`, mostly regular
expressions), which `MetadataAccumulator.runReconcilePass` did four or five times per journal object
on every reconcile pass; the quiescent steps (every 40th, which reconcile every replica) took over a
second each. Classifying each listed path once and keeping the answer while it is listed
(`JournalPathMemo`) took the seed from 641 CPU samples to 284 and its recording from 14 s to 10 s,
with no step over a second; journal serialization and hashing lead the profile now.

A seed decides everything the simulation chooses: the replicas and their storage, the sync tool's
behaviour, every operation and its arguments, the latency of every filesystem call (which decides how
concurrent work interleaves), which watch events are lost, and every name core draws:
`SessionDeps.ids` is the session's source of journal actor ids, staging, import and recovery file
names, device ids and rule ids, and the simulation seeds it (`SimIds`). So a replay is the same run:
the same steps at the same virtual times, line for line in the trace.
`SyncSimulationHarnessTest.aSeedReplaysTheSameVirtualTimeline` checks that.

A failing run stops at its first broken invariant. Its report has the seed, the configuration (each
replica's storage profile, the watcher's losses, the sync tool), the faults still armed,
the last steps of the trace, the end of the session log (each entry names its replica), the failing
replica's files with their hashes and its index's document rows, the history of a path whose file is
not its document's, the journal events behind a document the rebuild shows otherwise, and the sync
tool's state (conflict copies, deliveries under way). A seed that hits a failure listed
in `KnownIssues.knownFailures` (a finding already written up) stops
there. Such a seed is counted and printed instead of failing the test, so a long run goes on to find
new bugs. A replay of that one seed still fails.

`SimulationHarnessTest` and `SyncSimulationHarnessTest` check that the harness itself can fail: the
rebuild opening other files, a rewritten journal object, a logged programming error, two versions of
a write-once name meeting in the sync tool, a replica deleting a journal object, a damaged journal
object, and the app deleting a document's last copy (alone, after or before another process took
the same bytes, in its trash for a document it never trashed, or while another replica holds the
bytes at the same path) each fail the run, while the app deleting a copy another replica holds at
another path, or a bake's temporary file, does not. `DeliveryMidRemovalHarnessTest` checks, through
the real delete gate, that a delivery mid-removal landing before a delete that unlinks the path it
checked fails the run, while one before a claim stays, and that none lands over a document's only
copy. Storage with no publication primitive refuses the library. They also check that relinked
bytes count as held only with the relink chain's final target in the folder, that a replica joining
late with an empty folder ends up showing what the others show, and that a seed replays the same
virtual timeline.

## Long runs

`.github/workflows/simulation.yml` runs the simulation long, on demand only: nothing schedules it
and no push or release waits for it. Start it by hand (`gh workflow run simulation.yml`, with
`-f seeds=`, `-f steps=`, `-f first_seed=` and `-f budget_minutes=` to change the defaults) once per
branch that changes the session, index, journal, file system or sync code, on its last commit there
(AGENTS.md, "Bugs, reviews and done"). While iterating on a finding, replay its seed instead. With
`first_seed` empty it takes the day's block of seeds from 1000 on, keyed on the date, so it never
repeats CI's seeds 1..10 and a run on a later day covers fresh ones.

The run's seeds (300 of 400 steps by default) are split into six consecutive blocks, one job each,
all at once: `.github/scripts/simulation-seeds.sh` picks each job's block. Each job runs its block
under a time budget (`budget_minutes`, 20 by default, `npn.sim.budgetMinutes`): counted from the
test JVMs' start, no seed starts after it, and the seed under way finishes. So a slow runner runs
fewer seeds instead of timing out with no result, which is how 12 of the first 78 failed runs
ended. Each shard writes its counts (`npn.sim.reportDir`), each job adds them up on its page, and
the summary job adds up the jobs: it is green only when every seed asked for ran and none failed.
Six jobs is a trade: each repeats about three minutes of checkout, setup and compiling, but the
repository is public, so the hosted runners cost nothing, and 300 seeds take about a quarter of an
hour where 60 took as long on one runner (docs/SIMULATION_SPEED.md).

A seed of 400 steps costs about 9.6 s on a laptop core, and the eight shards run on eight cores at
that speed each (400 seeds took 9 minutes) on an otherwise idle machine; under contention from
another build it takes about 1.7 times as long, and a fork count that does not divide eight leaves
some shards waiting for a free JVM. The hosted runner (4 vCPUs) runs two test JVMs, the default,
which measured faster there than four. With them 60 seeds of 400 steps took the test task 5m12s in
one run and 9m35s in another with the same seeds and code: runners differ by almost a factor of
two, which the budget absorbs. The workflow's `--tests` filter must name the shards,
`dev.npn.core.sim.LibrarySimulationTest*`: the exact class name matches nothing since the seeds were
dealt over eight classes, and Gradle fails a filter that matches no test. When a seed fails, its job
uploads every seed's trace and the test report as an artifact kept 30 days: the failure's report is
only there, not in the log. ci.yml keeps running only the CI-sized test above, in its own
`simulation` job (its desktop tests job passes `-Dnpn.sim.seeds=0`, so the seeds do not run twice).

## How it works

- `SyncSimulation` holds the replicas. Each one (`SyncSimulation.Member`) has its own
  `InMemoryLibraryFileSystem` (its own storage profile), its own `SimReplica` (an
  installation id, `index.db` and `device.db`, a seeded id source, a log that names it), its own
  `Simulation` (generator, background operations, invariants, rebuild oracle), and sometimes a
  watched inbox folder. A step is one replica's operation, from its `SimGenerator`, or one of the
  sync tool's.
- `SimSync` is the sync tool, modelled on Syncthing and its kind. A `scan` of one device records
  what changed in its folder since its last scan (a new file, other bytes, a deletion) as a version
  with a version vector, and sends it to every other device. A delivery lands after a seeded delay
  (mostly seconds, sometimes minutes), so deliveries arrive out of order; one in ten comes twice.
  Some scans hold their deletions back a few minutes behind the rest (`scanDeletionsLast`), as
  Syncthing applies a pull's deletions last: another device's trash lands as its trash entry and
  journal object while the file at the document's path is still there.
  It is written under the tool's temporary name (`NpnPaths.isSyncTemp`: Syncthing, Nextcloud or
  Resilio, per seed) and renamed into place, so it lands whole: no tool of this kind (Syncthing,
  Nextcloud, Dropbox, Resilio) writes a file in place at its final name. A file written in place
  over a while comes from another process on one device (`EXT_CHUNKED_WRITE`), which the tool then
  carries to the others whole. Journal objects, OCR sidecars, device markers, staging files and PDFs
  travel alike, with their modification times. Before it replaces a file the
  tool checks the device did not change it since its last scan. Two versions neither descends from are
  a conflict: identical bytes merge, a modification beats a deletion, otherwise the newer mtime (then
  the higher device id) keeps the name and the other is kept as a conflict copy (Syncthing's
  `.sync-conflict-<date>-<time>-<device>` or Nextcloud's `(conflicted copy <date> <time>)`), which
  then syncs like any new file. A device given the folder later (`SyncConfig.joinsAt`:
  a quarter of the replicas after the first, at a step in the first half of the run) starts with an
  empty folder, which the tool fills with the latest version of every path over the same delays,
  while the app opens on it at once, as a second device set up later is.
- About a quarter of the seeds share the library with a device on a build from before acknowledgment
  records (`SyncConfig.olderBuild`): its installation marker is in every starting folder, and it
  never writes a record, so every keep gate stays shut for the whole run and every trash keeps its
  file in `.npn/trash/`, as in a library one device of which still runs 0.1.0.
- A seed may sync its replicas through a cloud remote instead (`SyncConfig.cloud`, about three
  seeds in ten): one in-memory remote (`SimRemote`) behind each session's own cloud sync, the
  app's real `SyncEngine` and `SyncService`, as rclone is in production, and no sync tool. The seed
  decides whether the remote folds case and reports SHA-256 or Dropbox's content hash, and whether
  some of its calls fail. Half of those that report no SHA-256 write a PDF in place
  (`CloudOptions.writesInPlace`): its first part, at most half, shows at the final name while the
  upload runs, and stays when the app dies then. Where calls fail, one such upload in ten is cut
  short by a lost connection, with the remote then gone for up to two seconds, for the uploader's
  cleanup too. A pass makes several of its calls at once.
  Each call waits a seeded stretch of virtual time. A replica connects as a user sets one up, with
  a first pass before anything is added on it; a step is then a replica's pass run to its end, or
  one started beside whatever comes next (other passes, its own session's work, a crash), or time
  for passes under way. A full sync is rounds of a pass on every replica and settling, until a round
  after the replicas settled changes nothing: settling rescans, which may find a file no pass has
  carried yet (one another process wrote on storage no watcher reports), and only the round after it
  carries that. The remote's faults are off at rest. What a pass installs from the remote counts
  as delivered, not as the app's own write, and a copy on the remote keeps a document's last copy.
- On request (`-Dnpn.sim.bisync=<percent>`, drawn for that share of the seeds without a cloud), the
  folder sync tool is rclone bisync through one remote instead (`SimBisync`, behind the same
  `FolderSyncTool` as `SimSync`): the shape cloud sync would take if the app left the whole folder
  to `rclone bisync --compare size,modtime,checksum --conflict-resolve newer --conflict-loser num
  --resilient --recover --resync-mode newer`. It follows rclone v1.75.1's `cmd/bisync`: each run
  compares both sides with the listings the device saved after its last successful run, acts on
  that listing without looking again, renames a conflict's loser `<name>.conflict<n>`, aborts when
  more than half of a side's files were deleted, and is killed or fails part way in some seeds (a
  failed run drops the listings: the next one recovers from the backup, or resyncs). Bytes it takes
  that its listing did not show, or that a resync overwrites, are its own loss (`clobbered`), and
  the last-copy check fails a run on them. It is off by default because it fails: see below.
- A full sync (`SimSync.flush`) lets every delivery under way land, scans every device and delivers at
  once, and brings each device every version another holds that its own does not descend from, until
  a round changes nothing. Two devices recording different bytes under one version vector would be
  a slip of the model, never the tool's, and fail the run rather than being settled quietly.
- `InMemoryLibraryFileSystem` implements `LibraryFileSystem` with the semantics of
  `JvmLibraryFileSystem`: publication without replacement by hard link or exclusive rename
  (`StorageProfile`), and `sameFile` through hard links.
  Each call suspends at least once and sometimes waits a seeded stretch of virtual time
  (`SimLatency`). It records every journal object, snapshot, OCR sidecar and device marker the app
  creates, every file the app removes, the last changes at each path and who made them, and every
  time bytes left a path (`Losses`).
- Its `external*` members are the outside world: an atomic write, a write in place in chunks over
  virtual time (`cp`, a scanner app), an overwrite in place or by rename, a touch (a new mtime over
  the same bytes), a delete, a move, a backup (which skips a file still being written) put back,
  a trashed document's file copied back where it was, keeping its mtime or with a new one
  (`EXT_PUT_BACK_TRASHED`), and sync-tool temporary files.
- `SimFaults` fails any filesystem method once or N times, at any path or under a prefix, before
  the call takes effect or after it landed. A `SimFaults.Stall` lets one call succeed, a while of
  virtual time late, as a network share or a slow SD card does.
  It also arms a delivery mid-removal (`SimFaults.Landing`, the generator's
  `DELIVERY_MID_REMOVAL`): the next time the app deletes a file, claims one away from its path, or
  either, a sync tool renames another device's new file into place there first, after whatever check
  the app made and before the unlink or the claim. It hooks the filesystem, not a caller, so it
  reaches every removal at a document path: a delete for good, an import's undo or take-back, a
  duplicate's removal, cloud sync's deletes, a bake's original another device's sync brought here,
  and a move's claim. A run found that window only by chance before (#107, #115, #127): a delete
  that unlinks the path it checked takes the newcomer, which the delete-authority invariant fails at
  once, while a claim takes the newcomer aside, finds it is not the document's, and puts it back.
  It lands only where another device writes and over a file the library can spare. So it lands at a
  document path, never under `.npn/` (every name another device writes there, a trash entry's
  included, holds the bytes the name says), nor at a recovery name the app put a file under here
  (its nonce is this device's alone: a bake moves its own original aside under one, and deletes it
  there). And it lands over bytes this folder's journal has deleted for good or relinked, has in the
  trash while the trash or keep store here holds them too, or that another document path here
  holds. Over a document's only file at a document path (a move's, a trashed document's file still
  at its path, which a restore takes back, or a restored one, whose keep-store copy the purge takes
  by the retention) it would be another device taking the document, which the outside world's
  overwrites already do; it waits for the next removal instead. No modelled replica sent it, so it
  is the outside world's change: what it replaces is not the app's loss, and the sync tool's next
  scan carries it on as this device's file. The trace says where it landed; at rest it is disarmed
  with the faults.
- `SimNames` is the one place the outside world's names come from, derived from `NpnPaths` and
  `JournalPaths`: a sync tool's temporary name (checked against `NpnPaths.isSyncTemp`), what is a
  journal object, and what the library writes once. `LibraryFileSystemContractTest` runs one
  contract over `JvmLibraryFileSystem` and `InMemoryLibraryFileSystem`, so the fake cannot drift
  from the real filesystem silently.
- `SimWorld` puts all time on one `TestCoroutineScheduler`. The sessions' scopes, their computation
  dispatcher (`SessionDeps.computation`), the watch's time source, Room's query dispatcher, the sync
  tool and every operation run on one `SimDispatcher` over a `StandardTestDispatcher`. `EpochClock`
  reads the scheduler's time. So every settle window, the 15-minute maintenance tick,
  `RESTORE_SETTLE_MS`, `WriteSettle` and the queue backoffs pass only when the simulation advances
  time. An operation that does not end within six virtual hours is a hang.
- A session's scope carries a `SimLife`, and so does every coroutine it starts, Room's queries and
  computation included. `SimDispatcher` runs a coroutine only while its life goes on: a hard crash
  (`SimReplica.hardCrash`) pauses the process, takes images of both databases between two
  transactions (`VACUUM INTO`, as a killed process leaves them committed), and kills it: nothing of
  it runs again, not even a `finally`. The next open runs over the images. A soft crash cancels the
  scope, so `finally` blocks still run, all of them to their end before the next session opens or
  the index is dropped: a host awaits its session's work before it closes a database, so work under
  a closed one would be the simulation's own doing (seed 91226304).
- The fakes are `SimPdfEngine` (any bytes starting `%PDF-` open; `text:` lines are the text layer,
  `pages:` the page count, so documents split; every split part is a new file, as PDFBox stamps a
  new document's `/ID` from the clock, so two replicas splitting one document make other parts),
  `SimXmpIO` (a bake writes the XMP packet as an `xmp:` line, so bake-in-place relinks),
  `GatedOcrEngine` (each page waits until the simulation lets it finish; the rebuild oracle's has no
  engine installed, so it runs no OCR), `SimWatchedFolder` (a watched inbox folder in memory, swept
  by the real `WatchedFolderImporter`) and in-memory thumbnails.
- `SimGenerator` picks an `OpKind` by weight, from one seeded stream per replica: the app's writes
  through the facets (a user's change to a seeded field among them: relabelled or removed), rescans,
  OCR completions, bake in place (also one whose move of the original aside lands but reports a
  failure while the app rescans back to back, so a rescan can list the original under its recovery
  name while the bake puts it back, one whose moves into place and back are both refused, one
  that cannot read the hash of a temporary file an earlier bake left at its path, one whose move
  of the baked bytes into place stalls past `WriteSettle.QUIET_MILLIS`, so the relink's own rescan
  finds the baked file settled and the original under its recovery name, and one whose move of the
  original aside is refused while the user renames the document, which can take the file while the
  bake looks for it to put back),
  multi-page imports and split (also one whose trash of the
  original fails while the sync tool scans the replica part-way, so a part it takes back may be on
  the other devices already), the relink of a missing document to other bytes, pages and thumbnails
  of a document drawn (`VIEW`), auto-match rule saves, deletes and toggles (whose
  field sets drive the storage-path rule, which moves documents on every replica), the watched folder
  where the replica has one (new, slowly written, known, overwritten and removed files, and sweeps,
  beside the importer each session runs with delete-after-import on or off), several operations at
  once (with external events landing while they run), an operation left running in the background,
  time steps, every external event, faults and deliveries mid-removal, crashes (a hard one
  included), close and reopen, and dropping the index, and a restore of a trashed document whose
  file is still at its path (`RESTORE_IN_PLACE`: one put back, or the copy the sync tool has yet to
  take away). Another
  device's journal objects and OCR sidecars are the sync tool's to deliver.

## Invariants

After every step, on every replica:

- No exception reaches a scope's handler.
- Nothing logged is a bug (`SimLog.isBug`): anything at `ERROR`, or a failure whose cause is a
  programming error (a failed `check` or `require`, null, bounds, casts, SQLite constraints).
  Expected failures pass: injected faults, a closed session, blocked writes, a refused publication,
  a file another process moved or replaced, a refused bake or a superseded import, and a bake
  displaced by a third file at its path while it was undone (`BakeDisplacedException`, logged as a
  warning, the original kept under a recovery name), whoever wrote that file.
- No operation throws such a bug either.
- A page or thumbnail drawn of a document is drawn from its own bytes (`SimPdfEngine`'s pages name
  their hash), and at rest a live document shows its page. A closed session leaves no file open.
- Write-once: no object the app published changes bytes, and every journal object the app wrote is
  named by its hash.
- A delete has a fact behind it: when the app takes a folder's last copy of a document's bytes (in
  the library's folders or its trash), that folder's journal has the document deleted for good, in
  the trash, or superseded by a relink (`SimDeleteAuthority`). A delete that leaves another copy in
  the folder is an extra copy's; a copy the sync tool is carrying another device's app's deletion
  (or other bytes) of to the folder is no copy, and one it is carrying there is. Another process's
  change on another device (a user saving over the file there) is nothing the app here can know of,
  so the file it is about to replace still counts. So does the document's own file when what goes is
  a bake's stale temporary file with the same bytes, while another replica holds them too: the app
  deletes a spare, and what the tool then replaces is the tool's (seed 6244535). Nor does a failed
  bake's output need a fact when another device's bake made the same bytes, still has them, and its
  relink landed here but the app had not read it when it asked for the delete (seed 79000282): until
  it does, the app can only take them for its own spare. An in-place
  restore, or an import that brought a trashed document back, that removed the trash's copy while
  the file it kept was another device's trash still on its way failed here
  (`InPlaceRestoreSimulationTest`). The harness tests of the last-copy check across replicas, which
  delete as the app with no fact on purpose, turn this one off.
- Acknowledgment records keep their rules: each one a replica publishes links to its previous
  record's hash, vouches only for journal objects that replica published from a transaction of its
  own, and claims another device's chain only through records whose objects are all in its folder
  (`SimPublications`). They are write-once, and under the writing device's own name.
- A trash records what it moved: a stat a `doc-trash` a replica publishes carries is one the app moved
  that document's bytes into `.npn/trash/` with. (That a trash which moved a file records it is the
  unit tests' to check: cloud sync's moves into the trash, carrying another device's trash, are the
  app's moves too, and a trash of the same document then rightly records none.)
- Index structure: every live row is at a document path, and a row waiting at a sentinel waits at
  its own (`missingSentinel`). OCR queue rows stay in their declared states, and neither their
  attempts nor the enrichment queue's go negative.

Across replicas, after every step:

- The sync tool never meets two versions of a name the library writes once (a journal object or
  snapshot, an OCR sidecar, a device marker): two writers published different bytes under one name.
- Nor two versions of a document name the app invented beside a taken one (`name (7f3a).pdf`,
  `(part 1, 7f3a)`, `(restored, 7f3a)`, or the counters before them) that the app placed on both
  devices, each holding bytes the name's token is of: such a name carries its bytes' hash, so two
  devices never invent one name for different files. Other bytes under a token name later (a bake
  in place) are that document's, and a name that was free (an import's own, a template's) is not
  judged.
- No replica deletes or moves away a journal object, nor another device's sidecar or marker.
- No two replicas share a device id.
- Through a cloud remote, no replica's cloud sync names the wrong document for a remote file: a
  manifest entry whose file still has the size and mtime it recorded names the document that file
  holds. A pass trusts such an entry without looking again, so one that names another document
  (another device's upload landing on a document a pass had just moved there, before the pass
  looked at the result) made that replica take the document for one the remote held, delete every
  other copy of it there as an extra, and the replicas never converged (#98).
- Nor does one delete there the last copy anywhere of a document linked to another (a relink) whose
  own bytes are in no folder and not in the cloud, unless a journal has either trashed or deleted
  (`SimRemote.violations`): the relink lets the old copy go for the new document's sake only.
- Nor does one install as a document the part its own upload left there, cut short, of a document its
  folder has whole (`SimRemote.judgeInstall`, #38). A part another device's upload left is not
  judged, nor one another device has installed: a device without the whole document cannot tell it
  from a damaged PDF (docs/SYNC_QUALIFICATION.md, S7).
- No replica blocks writes as `JOURNAL_DAMAGED`: objects are write-once and named by their hash, the
  tool delivers each whole by a rename and shows a file in transfer under its temporary name, and
  nothing deletes one, so a journal a library finds damaged is a bug.
- A watched folder's importer deletes only a file whose bytes the library has a document of: bytes
  a file in the replica's folder holds, or bytes a relink superseded whose final target, the relink
  chain followed to its end, a file in that folder holds. The folder asks for the proof that the
  library holds the document inside the delete, after the source's own check and before a last stat
  of the source, by the app's own rule (`mayBeDeleted`): when only the
  sync tool or another process took the document's bytes from the folder while that proof ran, or
  since (which it held when it was made), and the app took none, the delete is no finding, as it
  would be no finding a moment later. A delete with no proof, or after the app itself took the
  bytes, is one. So is a delete of a file a scanner has not finished: it has the file open through
  pauses of up to 20 seconds, and what it writes after the delete is lost.

At rest (every `quiesceEvery` steps, and at the end), deliveries under way land, faults are
cleared, OCR runs through and background operations end on every replica, the sync tool scans
every device once and lets those deliveries land (it runs through the day as well; frozen, it
would leave another device's trash unannounced, and the file still at its path would pass the
window as one come back), every replica rescans its folder, as the app does on Android at every
resume (on storage no watch reports on, nothing else would before the day ends), and then a virtual
day (`RESTORE_SETTLE_MS`) passes, so every trash, and every return those rescans found, is older than
the restore settle window by the rescans that follow: where no trash stat decides (a trash that
moved nothing, a delete for good), the app records the return of a document's own bytes as a restore
only once that window has passed (`JournalCoordinator.recordRestores`), counted both from the trash
and from when the session's rescans first found the file back, and before it a rescan shows such a
file for that scan only. A trashed document's bytes back with the stat its trash recorded stay in
the trash, and the last rescan must report each such file (`ScanReport.filesBack`): the at-rest
check that every settled PDF is a document allows exactly those. The day runs everything time brings (the 15-minute tick, the queues'
backoffs, and a trash purge after any rescan the watch starts). Then 20 virtual minutes pass and
every replica rescans. Half the time, and always at the end, that comes after a full sync, round
after round until a round leaves every folder equal (through the cloud: until a pass round after
settling changes nothing); replicas that keep changing their folders after six rounds (through the
cloud, eight) do not converge, which fails the run. Then:

- No replica blocks writes.
- On each replica: every live document's file holds its hash; every live row stores its file's
  size and mtime, the proof by stat the rescan, trash and import take from it (a file touched since
  was hashed and its row given the new stat); and every settled PDF in its folder is
  a live document, a known duplicate, or bytes a relink superseded (or, while doc-undelete is not
  written, a document deleted for good). A trashed document's own bytes back at its path is no
  exception: the rescan shows it, and records its restore once both windows have passed.
- On each replica, every live document its index has as waiting for OCR has a row on its OCR queue
  (`device.db`): the two are separate databases, and a process cut short between their writes left
  a row waiting for a run nothing owed it, so only a rebuild ran it, and published what the rules
  then set on its text.
- Verify library holds: it reports nothing but documents whose files are gone from the folder (a
  document is missing only while no file at a document path there holds its bytes), and every
  document the library lists as missing is among them, named by its library path, never its
  internal sentinel. A document it reports missing that the index has no row of (the journal shows
  it, the index lost it) is never one whose last copy in the folder the app took itself. The
  outside world and the sync tool, carrying out another device's change, are the faults this
  allows, and so is another device's import of a deleted document whose event came before its file,
  while the bytes are still held elsewhere. With no copy left, what took the file that import brought
  is judged, not the delete from before it (`tookOnlyCopy`): another process that took the library's
  last copy since is allowed (seed 80000008); the app taking it, on any device, is a finding, and so
  is a loss no folder recorded. After a full sync, no replica's folder holds a document any replica
  reports missing.
- Every file in the trash holds the bytes of the document its name names (the hash prefix
  `NpnPaths.trashPath` gives it): one holding other bytes is a file the trash took under a
  document's name, hidden from the library for good, since no rescan indexes the trash and neither
  the purge nor a restore touches it. A name without that prefix (a conflict copy) is not judged.
  Every keep store entry (`.npn/keep/`) holds the bytes its name is the hash of. The replicas run
  one build, so each one's records list `keep-v1` and the keep store is written once they have seen
  each other's (`KeepGate`): a run trashes into `.npn/trash/` first and into the keep store later,
  both kinds of entry side by side; with an older build's marker in the folder, into `.npn/trash/`
  only.
- No bake's original lingers: no file under a recovery name holds bytes a relink superseded while
  the live document they became has its own bytes at its path. The bake deletes its original once
  its relink stands, and the rescan one a crash (the simulation's hard crash stops a bake at any
  suspension point) or a failed delete left behind.
- A bake keeps its original in the keep store: after a bake that relinked the document, and whose
  original the app deleted from its recovery name, with no fault thrown in the folder meanwhile, the
  keep store holds an entry of the original's bytes (checked with the step's cheap invariants),
  unless the keep gate was shut as the bake decided: a device's marker that arrives before its first
  record shuts the gate until the record is here (seed 77000011). The gate counts as shut only when
  it was at every call made in the folder from the bake's own last one before it looked at the
  original to delete it, which is when it decides (`KeepGateAtBake`; `SimStrand` tells the bake's
  calls from other work's), and the bake made none in the keep store for its original, which it does
  only when it found the gate open. A gate that changed in that moment excuses nothing, so a finding
  there may be a bake that was right: look at when the gate changed. An original another hand took (a
  folder deleted during the bake) is no finding. The bake's own relink rescans, and that rescan
  leaves the original under its recovery name to the bake (`BakeAsides`), which keeps it before it
  deletes it. A bake whose rescan comes within the settle window of its write finds the baked file
  too young to hash and leaves the original anyway; only the stalled bake shows a rescan that would
  take it.
- **Rebuild oracle**, on each replica: a fresh replica opens over a copy of its files with empty
  databases, rescans to rest, and must show the same library (`LibraryView`, `diff`). That covers
  live documents with their path, tags, field values and reviewed flag, the documents in the trash
  with the path each was trashed from and the same metadata, the deleted state of documents both
  indexes have, field definitions, the styles of the tags in use and every tag no document carries
  (a created tag, styled or not), review mode, storage path rule,
  trash retention, saved views and auto-match rules. Device-local data is left out on purpose:
  device id, queues, enrichment marks, thumbnails, OCR state and page counts, the creation date
  each document's PDF gives (`createdAt`, read from the file again), a row's stat, rows hidden as
  missing or deleted that only the live index remembers, and which of several
  identical files is a document's path. A replica that is behind (the sync tool has not brought it
  everything yet) is judged on what it has: its index must show what its own folder holds. The
  rebuild publishes nothing but its device marker, and its own OCR sidecar of a document the folder
  held no sidecar of (the live replica's runs of it failed until its queue gave up; the rebuild,
  with no engine, keeps the text layer). Anything else it publishes (a restore, a move, a field
  seeding) is a write the live replica owed the library, and fails the run. Its first rescan's trash
  purge deletes files in the trash and records nothing, so it changes nothing compared.
- What each replica wrote under a device's name in the library (sidecars, markers) is under its own.
- **The app never removes a document's last copy**: every document some replica's index has a row
  for, that no replica's journal deleted for good or relinked onto other bytes, and that no
  replica's folder holds a file of, was never taken by the app while it was the library's last
  copy. Each folder records every time bytes left a path (deleted, or replaced by other bytes; the
  same bytes written again take nothing): when, by whom (the app, in its trash or elsewhere; the sync
  tool, carrying out another device's change, so never the cause itself; or the outside world), and
  whether no other file held them, there or in another replica's folder. A copy another replica
  holds at the same path does not count, since the sync tool carries the change there and takes it
  too. Two kinds of file are none of the library's copies and count neither way: an import's staging
  file (a copy of the import's source) and a bake's temporary file (output no journal names until
  the bake's relink, which a failed bake discards). A bake's temporary file whose bytes a journal
  object in the folder names as a relink's target is a copy, though: a bake undone after its relink
  landed parks the document's bytes there. Any loss of the library's last copy by the app
  is a finding, whatever happened to the bytes before or after, but in its trash or keep store
  (the purge, a delete for good) for a document the replicas' journals, taken together, had in the trash at that
  time, or had restored after a purge already took a copy of it (the user restored past the
  retention), or had restored before another process took the restored file from its path (the user
  deleted what they had restored; once the restoring replica syncs, the tool carries that delete, or
  the restore's move out of the trash, to the other replicas' copies): a replica that had not seen
  the restore yet purges its copy by the retention too.
  A document whose only file the app deleted shows as missing in the live
  index and in a rebuild alike, so the rebuild oracle cannot see it.
- After a full sync, **convergence**: every replica shows the library the first one shows, by the
  same comparison, a row only one of them remembers for a document neither shows excepted.
- After a full sync, no replica shows a live document as missing while a folder's trash or keep
  store holds its bytes. A restore, an Undo or an import of the same bytes on a device that had another device's
  trash event but not yet its file move claims the file still at the document's path, which the
  move then takes away into the trash; so does a trash whose commit failed and whose file could not
  be put back. The rescan brings such a copy back (`StrandedTrashCopies`; the second kind after the
  restore settle window, which the day at rest lets pass). Left in the trash, it goes with the first
  purge on a device that had not seen the restore yet, the library's last copy.
- After a full sync through a cloud remote, the remote's trash holds no copy of a document every
  replica shows live. Its purge keeps an entry while the document is live, so a copy an earlier trash
  left there (a replica that parked its file under a name of its own uploaded a second entry, and the
  restore moved one back) would stay for good, bytes the user can neither see nor purge (#39).
- After a full sync, every replica's keep gate waits only for a device that published no
  acknowledgment record anywhere (a session cut short before its first, known by its marker alone):
  every replica runs this build, and the sync carries every device's records. Cloud sync once
  uploaded none, and the gate never opened in a cloud-synced library. With an older build's marker
  in the folder, every gate waits for that device.
- After a full sync, no seeded field a user relabelled or removed shows its seed's label again on
  any replica (no step writes a seed's label, so one back took a seed over the user's change).
- Last, the log and the scope handlers once more: the rebuild oracles log into the same world, and
  after the run's final rest no step's cheap check follows.

## Known issues

`KnownIssues` (in `Simulation.kt`) holds the switches and the known failures, each with a comment
that names the finding; a known failure is listed by the phrases its message holds. Fixing a finding
means turning its switch off (or removing its `knownFailures` entry) and making a long run pass.

- **The app writes no `doc-undelete` yet**, `KnownIssues.DELETED_RETURNS_UNRECORDED`: the
  documented cost of keeping builds from before the op working (`JournalOp.DocUndelete.WRITTEN`,
  ARCHITECTURE.md 6.4). A document deleted for good whose bytes come back is live on the device that
  imported them, for that session, and in the scan that finds the file, and nowhere else, so devices
  disagree, and a device disagrees with a rebuild of its own index. Off by itself once the op is
  written.

- **Cloud replicas may name a document differently**, `KnownIssues.CLOUD_NAMES_MAY_DIFFER`: cloud
  sync settles a document's name one rename at a time, each waiting while its name is taken here,
  so two documents that swapped names (or a chain of renames) stay apart. A cloud seed's
  convergence check compares the libraries without document paths, and traces the paths that
  differ. Off once renames are settled with a temporary name.

## Finding: rclone bisync loses documents

Run with `-Dnpn.sim.bisync=40` over seeds 1..80 (250 steps), nearly every bisync seed failed the
last-copy check (Syncthing-like and cloud seeds passed). Each loss is the only copy of a live
document, taken by bisync acting on a listing older than the file:

- **Two devices' runs at once** (about half): one lists the remote, the other uploads a new file at
  a path the first saw deleted locally; the first's deletion then removes the upload, and the
  uploader's next run deletes its own copy as a remote deletion. bisync locks a device's listings,
  not the remote.
- **The app writing during a run** (about a third): a file imported or moved into a path after the
  listing is replaced by the remote's copy, or deleted as a deletion the remote made.
- **A resync** (the rest; the majority once runs never overlap): every device's first run, and a
  run after a failed one with no backup listing, copies the newer of two different files at one
  path over the older (two devices that each imported `inbox/scan.pdf` before their first sync).

With runs made exclusive (no two devices at once), the app's writes during a run and resyncs still
lost documents in about two thirds of the bisync seeds. The cloud sync engine (`core.sync`) checks
every remote move and delete against a fresh `stat` and every local one against the file's hash,
never deletes or replaces to settle a conflict, and treats a missing remote file as unknown, which is
what these losses lack.

## Adding an operation

1. Add an `OpKind` with a weight.
2. Plan it in `SimGenerator.plan`. Use a `Planned.Act` for a call into
   the session (it may run concurrently or in the background, so add it to `CONCURRENT_KINDS` if it
   should). Use a `Planned.Control` for something done to the world, marked `instant` when it needs
   no scheduler (an external file change, a fault), so it can land during a group (`DURING_KINDS`).
   Draw every choice from the generator's `random`, and describe the step fully in its text, since
   the trace is all a failure shows.
3. If the outcome can be an expected failure the classifier does not know, teach `isBugFailure`
   why. Do not catch it in the operation.

## Adding an invariant

Cheap checks on one replica (a query or a walk over the in-memory files) go in
`Simulation.checkCheap`; checks across replicas in `SyncSimulation.checkAcross`. Checks that only
hold at rest go in `Simulation.checkAtRest` or `SyncSimulation.quiesce`. Rebuild-comparable state goes
in `LibraryView`, together with a line in `diff`. Leave out only what a rebuild cannot know, and say
why next to it. Fail through `fail(...)`, which attaches the seed and the trace.

## What it does not model yet

- **A hard crash inside a transaction.** A hard crash waits for an instant between transactions
  (`SimReplica.hardCrash`); one inside a transaction would roll it back, which is the database of a
  moment before, but what the process did to files during the transaction would stay. Modelling
  that needs file-backed databases copied at the crash point.
- **The sync tool losing a file it delivered**, or a device that never syncs again. The tool here
  delivers everything eventually, and never damages a file: it writes nothing in place.
- **Directory renames and deletions** by the sync tool: it syncs files, and folders follow them.
- **Devices that leave**, or come back after a long time away: a replica that has joined takes part
  to the end.
- **AI** (enrichment, edit runs, chat, AI OCR): the AI endpoint is disabled.
- **Snapshots.** The app no longer compacts the journal: it writes no snapshot and deletes no
  object, and reads the snapshots earlier builds wrote. The simulation makes none, so it does not
  exercise folding a snapshot beside the objects it replaced; `CompactionReconcileTest`,
  `OlderBuildSnapshotTest` and `UndoneCompactionTest` do.
- **Mixed-build libraries**: another build's writes and fold, and a build newer than this one (an
  op or a field type this build refuses), are not modelled: every replica runs this build. Two of
  0.1.0's tag writes are, as operations of their own: a style left on a name nothing carries
  (`LEGACY_UNUSED_STYLE`) and a rename of a created tag that leaves its marker behind
  (`LEGACY_RENAME_TAG`), which half the time this build then deletes.
- **mtime-preserving overwrites** of the same size: every generated PDF has a size of its own, and
  an overwrite in place gives the file a new mtime. No two files of one size are given one mtime, in
  any replica's folder (`SimMtimes`): two of them with one stat, one renamed over the other, would be
  such an overwrite.
- **The app's temporary files under one name on several devices**: a bake writes
  `<document>.npnbake.tmp`, which the sync tool copies to other devices like any file, where it can
  replace the temporary file of a bake of the same document under way there. The simulation counts
  the bake that then fails to verify as refused, an expected outcome, and does not yet check that a
  bake installs only its own bytes.

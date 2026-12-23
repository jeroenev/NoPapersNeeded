# ADR 0002: No stored snapshot of the folded journal

Status: accepted. How it works now: [ARCHITECTURE.md](../../ARCHITECTURE.md), 4.3 and 5.3.

## Context

A session builds its `FoldedState` by replaying every event in the index, at its first write or
rescan, which the initial rescan makes every start. That cost grows with every edit ever made. A
device-local snapshot of the state, keyed by the events it covers and by
`MetadataAccumulator.PROJECTION_VERSION`, would replace most of the replay.

Measured on a 16-core desktop, other builds running, medians of 7 to 9 runs, on synthetic libraries
of small files with 7 to 8 events a document. The snapshot column is a lower bound: a flat binary
file of the winning events alone, read and applied, with no check that it is current.

| Documents | Journal objects | Events | Replay before | Replay reading one column | Snapshot, at best | Open and initial rescan |
|---|---|---|---|---|---|---|
| 5,000 | 17,500 | 37,500 | 143 ms | 74 ms | 12 ms | 560 ms |
| 20,000 | 70,000 | 150,000 | 520 ms | 339 ms | 70 ms | 2,277 ms |

## Decision

No snapshot. The replay reads one column instead of whole rows (`allEventJson`), and the periodic
reconcile stops at an unchanged listing.

- A snapshot would take at most 11 to 12% (62 and 269 ms) off a start that runs in the background: the
  library shows from the index before any fold.
- It would need a stored form of every register of `FoldedState`, kept in step with every
  change to them, and a proof at each load that it covers exactly the events in the index. A
  mistake there shows wrong metadata, or builds a tag removal on wrong dots, which syncs.
- It shrinks only when the same values are edited again and again. In the measured libraries, where
  every other title was edited once, 93% of the events were still in the state.

## Reopen when

A start on a real library or a phone shows the replay itself taking seconds. Neither was measured.

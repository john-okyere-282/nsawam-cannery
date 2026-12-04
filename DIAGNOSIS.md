# Diagnosis check-in (before any code change)

Observations from running the unmodified program with the stress harness.
Expected answer (from `data/EXPECTED.txt`): grand total 822257, held cases 73815, 740 held-run notes.

## Evidence

| Command | Wrong runs | Runs with a crashed worker | Readers opened / closed |
|---|---|---|---|
| `stress 500 8` | 500 of 500 | 162 | 75000 / 0 |
| `stress 50 1` | 0 of 50 | 0 | 7500 / 0 |
| `stress 50 2` | 50 of 50 | 5 | 7500 / 0 |
| `stress 50 16` | 50 of 50 | 17 | 7500 / 0 |

`run` (8 threads) prints different, too-low totals on each execution and sometimes a stack trace
from a worker thread (`ArrayList$Itr.next` called from `addWarning`).

## What I observe

**Deterministic (happens every time, with any number of threads)**
- Log readers are never closed: opened 7500, closed 0 even on 1 thread.

**Intermittent, only with more than one thread**
- Totals, held cases and held-run note counts come out too low, and differ from run to run.
- With 1 thread the result is always correct, so the counting logic itself is right.

**Intermittent crash, gets worse under load**
- A worker thread dies with an exception inside `addWarning`. Crashed runs: 5/50 at 2 threads, 17/50 at 16 threads, 162/500 at 8 threads.
- A crashed run loses the rest of that file, so its totals are far too low.

## Suspects (to confirm in the next step)
- Shared `HashMap`, `long` and `ArrayList` updated by several threads with no coordination.
- `processFile` opens a reader and never closes it.
- `tally` ignores whether the pool actually finished.

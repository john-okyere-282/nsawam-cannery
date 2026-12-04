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

---

# Full diagnosis (written after the fixes)

The original program is `BatchTally.java` at commit `82ba0d6`.
One fact explains most of what the team sees: **with one thread the original is always correct** (50 of 50 runs).
Every wrong total and every crash needs two or more threads working at the same time.

## Defect 1: Shared tallies updated by several threads with no coordination (wrong totals)

**Where:** `processFile` updates three shared fields from up to 8 worker threads.
- `heldCases = heldCases + value` is three steps: read, add, write. Two threads can read the same old value, so one of the two additions is lost.
- `totals.put(key, totals.getOrDefault(key, 0L) + value)` has the same read-add-write problem, on a `HashMap` that is not safe for concurrent use.
- `addWarning` checks whether a note exists, then adds it. Two threads can both pass the check, and both write into an `ArrayList` that is not safe for concurrent use.

**Why it is intermittent:** the result depends on exactly when the operating system switches between threads, which differs on every run. Nothing fails visibly. The numbers are just too low, by a different amount each time. One thread never overlaps with itself, so it never happens there.

**Why it shows up under load:** more threads and more records mean more overlapping updates. In the original, 499 to 500 of 500 runs were wrong on 8 threads, and 200 of 200 on 16 threads.

**Business risk:** the printed totals look normal and differ from run to run. Nothing tells the reader they are wrong.

## Defect 2: Worker threads crash and drop the rest of their file

**Where:** `addWarning` loops over the shared `ArrayList` with a for-each while other threads add to it. The stack trace shows `ArrayList$Itr.next` called from `addWarning` (line 62), and the exception is `java.util.ConcurrentModificationException`. I confirmed this by running the original code (commit `82ba0d6`) 12 times with `run` and reading the first line of every worker crash: all of them were `java.util.ConcurrentModificationException`. The list iterator detects that the list changed during the loop and throws.

**Why it is intermittent:** it only happens if another thread adds to the list during the exact moment of the loop. At 2 threads, 5 of 50 runs crashed. At 16 threads, 17 of 50 did (the 16-thread run was a separate 50-run experiment). Over 500 runs on 8 threads, 120 to 178 runs had a crash.

**Why the pool hides it:** tasks were started with `pool.execute`, so an exception just ends that worker thread. The job carries on and prints totals that are missing the rest of that file.

**Business risk:** the crash is visible in the log, but the totals are printed anyway and are wrong by a large amount (one run totalled 265205 against 822257).

## Defect 3: Log readers are never closed (resource leak)

**Where:** `processFile` opened a reader and never closed it. Opened versus closed: 75000 / 0 over 500 runs, and 7500 / 0 over 50 runs on a single thread.

**Why it is deterministic:** it happens on every file, every run, with any number of threads. It does not depend on timing.

**Why it looks like a "only after a while" problem:** each leaked reader holds an operating-system file handle. The job runs fine until the process hits the limit on open files, then it stops working. A nightly job that runs for a long time, or a server that keeps the process alive, gets there eventually.

**Business risk:** the job eventually fails or grinds to a halt. This is what the team reported as "too many open files".

## Defect 4: Failures were hidden (latent, not seen in the stress run)

- `awaitTermination` returns `false` on a timeout, and the result was never checked, so a job that timed out looked finished.
- An unreadable file printed "could not read" and continued, giving a short total.
- A record with an unknown type (such as a future `REWORK`) matched neither `if`, so it was skipped with no error.

**Business risk:** these make Defect 1 worse. The program has no way to say "I could not count everything".

## Which is most dangerous for this business: Defect 1

The morning shift uses these totals to decide what is ready to ship and what is on hold. In the original, every run produced wrong totals (500 of 500 in 2 of 3 repeats), and they changed from run to run, so nobody can even compare two runs to catch it. Quality-hold cases are counted apart because held stock cannot be shipped, so a held-case count that comes out low understates how much stock is blocked. Defect 3 stops the job outright and Defect 2 leaves evidence in the log. Defect 1 is the only one that gives a confident, wrong answer that people act on, which is why the team ended up recounting by hand.

## Before and after (stress harness, 3 repeats each)

| Version | Command | Wrong runs (3 repeats) | Runs with a crashed worker | Readers opened / closed |
|---|---|---|---|---|
| Original | `stress 500 8` | 499, 500, 500 | 144, 178, 120 | 75000 / 0 |
| Original | `stress 200 16` | 200, 200, 200 | 59, 73, 65 | 30000 / 0 |
| Fixed | `stress 500 8` | 0, 0, 0 | 0, 0, 0 | 75000 / 75000 |
| Fixed | `stress 200 16` | 0, 0, 0 | 0, 0, 0 | 30000 / 30000 |

The fixed program also passes the test suite (17 checks), which includes 5 runs each on 1, 2, 8, 16 and 32 threads (configurable with `-Dtally.test.runs`).
I did not measure run time, so I make no speed claim.

# Working notes (one entry per step)

## Step 1: Evidence and DIAGNOSIS.md
- Ran `stress` at 1, 2, 8 and 16 threads before changing code.
- Key finding: 1 thread is always correct, so failures need overlapping threads. More threads means more failures.
- Reader leak is independent of threads (always opened != closed), so it is deterministic.
- Lost update: `x = x + v` is read, add, write. Two threads can read the same old value, so one update is lost with no error.
- Committed DIAGNOSIS.md before the first code change, because the brief requires it.

## Step 2: Fix the reader leak
- Change: 	try (BufferedReader r = openLog(f)) { ... } in processFile (try-with-resources).
- Why: close() is called automatically when the block exits, normally or by exception. A manual close() at the end is skipped if an exception happens first. finally works but is longer and easier to get wrong.
- Result: readers opened 7500, closed 7500 on both 1 and 8 threads. Closed even in runs where a worker crashed (14 of 50 at 8 threads), because the close runs during exception unwinding.
- Still broken (expected): totals wrong and workers crash at 8 threads. Those are separate defects (steps 3 and 4).

## Step 3: Fix the data races
- heldCases: long -> LongAdder. Built for many threads adding to one number; per-thread cells are summed on read, so no lock.
- totals: HashMap + get/put -> ConcurrentHashMap + merge(key, value, Long::sum). merge is one atomic read-add-write per key; different lines do not block each other.
- warnings: ArrayList + manual loop -> ConcurrentHashMap.newKeySet(). The original was a set in disguise (add only if absent); Set.add does check-and-insert atomically. This also removed the loop that threw the exception.
- Rejected: synchronized on processFile. Correct but one thread at a time, so it throws away the point of the pool.
- Stress after: 500x8, 200x2, 200x16, 300x32 all 0 wrong, 0 crashes, readers opened == closed.
- Side effect: the worker crashes stopped, because they were caused by the shared ArrayList. A task that throws for another reason (e.g. a malformed line) would still die silently. That is step 4.

## Step 4: Failures must be visible
- Problem: `pool.execute` plus an unchecked `awaitTermination` meant a task that threw (bad line, unreadable file) died silently, and a timeout went unnoticed. The result was a quietly short total.
- Decision: fail loudly. A wrong total the morning shift trusts is worse than a failed job that someone investigates.
- Change: `invokeAll(tasks, 1, MINUTES)` then `get()` on every Future (rethrows a task's exception in the main thread, and a timed-out task is cancelled so get() throws too). Pool is closed by try-with-resources.
- `processFile` now throws IOException instead of printing and continuing, and a malformed line throws a clear error with file and line number.
- Behaviour change (deliberate): an unreadable file used to print a message and continue; now the job fails. Output on good data is unchanged.
- Test: a file with `...,STANDARD,abc` makes `run` exit 1 with `bad record at data\ZZ_bad.log:1`; after removing it, run reports 822257 / 73815 / 740 again.
- Stress after: 500x8 and 200x16 all correct, readers opened == closed.

## Step 5: Make a new kind of record impossible to miss
- Problem: the old if / else-if on a type string silently ignored any type it did not know. A new REWORK type would have vanished from every total with no error.
- Change: `sealed interface RunRecord` with one record per kind (`Standard`, `QualityHold`). Counting rules live in one method, `apply`, which is a `switch` over the sealed type with NO `default`.
- Two safety nets:
  1. Code side: adding `record Rework ... implements RunRecord` without a case in `apply` fails to compile ("the switch statement does not cover all possible input values"). Verified on a temp copy.
  2. Data side: a log line with an unknown type name throws `unknown record type: REWORK` and fails the job. Strings cannot be checked by the compiler, so `parse` is the one place with a default, and it throws.
- Why a `default` would be wrong: it satisfies the compiler for any new type, so the new type falls into it and is dropped, which is the original bug again.
- Behaviour change (deliberate): unknown types used to be skipped silently; now they fail the job. Output on good data is unchanged (822257 / 73815 / 740).
- To add Rework later: (1) add a record to RunRecord, (2) add a case in `parse`, (3) add a case in `apply`. The compiler enforces (3).
- Stress after: 500x8 and 200x16 all correct, readers opened == closed.

## Step 6: Improvement - automated tests (`src/test/java/BatchTallyTest.java`)
- Why this one: the business wants trustworthy numbers and a safe way to add Rework. Tests keep that true after we leave. The stress harness only checks totals; it does not check the counting rule per record kind, or that bad input fails.
- Why no JUnit: the README promises plain Java with no dependencies, so the tests are a plain program (exit 0 pass / 1 fail).
- What it checks (13 checks): totals correct on 1/2/8/16/32 threads x 20 runs; readers opened == closed; Standard and QualityHold counting rules and duplicate-note handling; unknown type and non-numeric count rejected; a short line fails the file and names the line (uses a temp file, never touches data/).
- Proof the tests can fail: in a throwaway copy I put back the lost-update code (`put(getOrDefault + v)`). The 1-thread check still passed, and the 2/8/16/32-thread checks all failed (20 of 20 runs wrong).
- Result on the real code: 13 checks, 0 failed.

## Step 7: Documentation and evidence
- Before and after stress table (3 repeats each) and the full diagnosis are in DIAGNOSIS.md. Design reasoning is in DESIGN.md. Mermaid diagrams are in README.md.
- Most dangerous defect: lost updates, because the totals look normal and are wrong, and differ from run to run.

## Step 8: Hygiene review fixes
A review of the submission found these problems. Each one and its fix:
- Readability: removed the leftover "right?" comment and wrote a plain reason the shared types are safe; renamed `expectedScalar` to `expectedHeld`; replaced wildcard imports with explicit ones.
- Structure: moved `generate()` out of the production class into `DataGenerator`; split `tally` into `processAllFiles` (orchestration and timeout) and `grandTotal` (aggregation).
- Robustness: `parse` now checks for exactly 4 fields and throws a clear message, so no `ArrayIndexOutOfBoundsException` is used for control flow; the type is checked before the count; a `CancellationException` from the timeout is turned into a `TimeoutException`.
- Observability: the stress harness now prints the stack trace of a crashed worker.
- Configuration: `FILES` and `RECORDS_PER_FILE` moved to `DataGenerator` and labelled as sample-data settings. Removed `pom.xml` so there is one build path (`javac`).
- Tests: no static mutable state; load size reduced to 5 per thread count and configurable; 4 new checks (field count x2, type before count, timeout). 17 checks pass, 5 runs in a row. Mutation check: the old lost-update bug still fails the 2/8/16/32-thread checks.
- Docs: README now says it documents the corrected program and uses portable commands; DIAGNOSIS.md now states the confirmed exception (`ConcurrentModificationException`, seen in 12 runs of the original) instead of hedging.
- Verified after the changes: stress 500x8 and 200x16 all correct with readers opened == closed; `run` prints 822257 / 73815 / 740; regenerating the data leaves `data/` unchanged in git.

# Design decisions

Each decision names the choice, the alternative I rejected, and the reason.
The goal throughout: the totals are right every time, without serializing the work, and a new kind of record cannot be silently missed.

## 1. Close readers with try-with-resources
- **Chosen:** `try (BufferedReader r = openLog(f)) { ... }`.
- **Rejected:** calling `r.close()` at the end of the method (skipped if an exception is thrown first), or a `finally` block (works, but longer and easier to get wrong).
- **Evidence:** readers opened == closed on every stress run, including runs where a worker failed.

## 2. Pick a different tool for each shared field
| Field | Chosen | Why |
|---|---|---|
| Held-case total | `LongAdder` | Made for many threads adding to one number. Threads add to separate cells and the sum is read at the end, so they do not wait on each other. |
| Cases per line | `ConcurrentHashMap` with `merge(key, value, Long::sum)` | `merge` does the read, add and write for one key as a single atomic step. Threads on different lines do not block each other. |
| Held-run notes | `ConcurrentHashMap.newKeySet()` | The original was a set written by hand (add only if absent). `Set.add` does the check and the insert atomically. |

- **Rejected: `synchronized` on `processFile`.** It would be correct but would let only one thread work at a time, which throws away the point of the thread pool. The brief also rules it out.
- **Rejected: `AtomicLong` for the held total.** It is correct too. `LongAdder` is built for many writers and the total is only read at the end, so it was the better fit. For 150 files the difference is small, and either choice is defensible.
- **Behaviour note:** the notes moved from a `List` to a `Set`. The original already stored each note only once, so the count reported is the same (740).

## 3. Make failures visible
- **Chosen:** `invokeAll(tasks, 1, MINUTES)` and then `get()` on every `Future`, inside `try (ExecutorService pool = ...)`.
  - `get()` rethrows a task's exception in the main thread, so a failed file fails the job.
  - A task still running at the timeout is cancelled, and `get()` throws for it, so a timeout cannot pass unnoticed.
  - The pool closes itself.
- **Rejected:** keeping `execute` and an uncaught-exception handler, which only counts crashes and still prints a wrong total.
- **Decision on bad data:** fail the whole job, not skip the file. A total the morning shift trusts but that is missing a file is worse than a job that stops and gets looked at.
- **Deliberate behaviour changes (output on good data is identical):**
  - An unreadable file used to print a message and continue; now the job fails.
  - A malformed line fails with the file name and line number.
  - An unknown record type used to be skipped; now the job fails.

## 4. A sealed type for record kinds (how Rework is added safely)
- **Chosen:** `sealed interface RunRecord` with one `record` per kind (`Standard`, `QualityHold`). One method, `apply`, holds all the counting rules as a `switch` over that type **with no `default`**.
- **Rejected:** the original `if (type.equals(...)) ... else if (...)`. It compiles whatever you add and silently ignores anything it does not recognise.
- **Why no `default`:** a `default` would accept any new type and drop it, which is the original bug.

### Adding Rework
1. Add `record Rework(...) implements RunRecord {}`.
2. Add a `case "REWORK"` in `RunRecord.parse`.
3. Add a `case RunRecord.Rework r ->` in `apply` with its counting rule.

Step 3 is enforced. If it is forgotten, the build fails with "the switch statement does not cover all possible input values". I checked this on a copy of the code. If step 2 is forgotten, a `REWORK` line in the logs makes the job fail with `unknown record type: REWORK`. Strings cannot be checked at compile time, so that is the one place with a `default`, and it throws.

I do not know the counting rules for Rework, so I did not invent any.

## 5. Improvement: automated tests
- **Chosen:** `src/test/java/BatchTallyTest.java`, a plain Java program (exit 0 or 1) with 13 checks.
- **Why:** the stress harness only compares totals. The tests also check the counting rule for each record kind, that readers are closed, and that bad input fails with a useful message. They give the next engineer, especially the one adding Rework, a quick way to find out whether they broke the counting.
- **Why no JUnit:** the README promises no dependencies.
- **They can fail:** with the lost-update code put back in a throwaway copy, the 2, 8, 16 and 32-thread checks all failed.

## Limits
- Counting is correct as long as the log files are well-formed. Bad data now stops the job instead of being skipped.
- I did not measure speed. The fix avoids a global lock, but I make no performance claim.

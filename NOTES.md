# Working notes (one entry per step)

## Step 1: Evidence and DIAGNOSIS.md
- Ran `stress` at 1, 2, 8 and 16 threads before changing code.
- Key finding: 1 thread is always correct, so failures need overlapping threads. More threads means more failures.
- Reader leak is independent of threads (always opened != closed), so it is deterministic.
- Lost update: `x = x + v` is read, add, write. Two threads can read the same old value, so one update is lost with no error.
- Committed DIAGNOSIS.md before the first code change, because the brief requires it.

## Step 2: Fix the reader leak
- Change: 	ry (BufferedReader r = openLog(f)) { ... } in processFile (try-with-resources).
- Why: close() is called automatically when the block exits, normally or by exception. A manual close() at the end is skipped if an exception happens first. inally works but is longer and easier to get wrong.
- Result: readers opened 7500, closed 7500 on both 1 and 8 threads. Closed even in runs where a worker crashed (14 of 50 at 8 threads), because the close runs during exception unwinding.
- Still broken (expected): totals wrong and workers crash at 8 threads. Those are separate defects (steps 3 and 4).

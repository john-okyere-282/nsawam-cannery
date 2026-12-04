# Working notes (one entry per step)

## Step 1: Evidence and DIAGNOSIS.md
- Ran `stress` at 1, 2, 8 and 16 threads before changing code.
- Key finding: 1 thread is always correct, so failures need overlapping threads. More threads means more failures.
- Reader leak is independent of threads (always opened != closed), so it is deterministic.
- Lost update: `x = x + v` is read, add, write. Two threads can read the same old value, so one update is lost with no error.
- Committed DIAGNOSIS.md before the first code change, because the brief requires it.

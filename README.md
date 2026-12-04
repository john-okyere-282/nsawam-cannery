# Nsawam Cannery: Nightly Production Tally

Starter repository for the **Java Advanced** applied lab. Read the lab brief
alongside this repository; it explains the business, what you must deliver, and how
your work is assessed.

## What this is

This is the night job that reads the day's shift logs, one file per production line per shift, and totals the shippable cases each line produced, with quality-hold cases counted apart. It passes casual use, but under load it is unreliable: the totals are
sometimes wrong, now and then it crashes, and it leaks resources the longer it runs.
Your job is to work out why, fix it properly, and prove it is fixed, without changing
what it reports.

## Running it

Plain Java, no external dependencies. You need JDK 21. Sample data is already in `data/`.

```bash
javac -d target/classes src/main/java/BatchTally.java

# run the job once and print the line totals
java -cp target/classes BatchTally run

# reproduce the failures: runs the job many times and compares each result
# with the known correct answer (default 200 runs on 16 threads)
java -cp target/classes BatchTally stress
java -cp target/classes BatchTally stress 500 8     # runs, then threads

# regenerate the sample data (optional; rewrites data/ and the expected answer)
java -cp target/classes BatchTally generate
```

Run `stress` first, before changing anything. It is your evidence: note how many runs
come out wrong, how many had a worker thread crash, and the count of log readers opened
and closed. Run it again after each fix.

## Tests
Dependency-free tests live in `src/test/java/BatchTallyTest.java`. They exit 0 if all pass and 1 if any fail.
```bash
javac -d target/classes src/main/java/BatchTally.java
javac -cp target/classes -d target/test-classes src/test/java/BatchTallyTest.java
java -cp "target/classes;target/test-classes" BatchTallyTest     # use ':' instead of ';' on Linux/macOS
```
Run them before and after any change, especially when adding a new kind of run record.

## Architecture

The whole program is one source file, `BatchTally.java`. The diagrams show how a run flows and how record kinds are modelled.

### How a run flows

```mermaid
flowchart TD
    CLI["main: run / stress / generate"] --> TALLY["tally(threads)"]
    TALLY --> LIST["listData(): *.log files in data/"]
    LIST --> POOL["Fixed thread pool, one task per file"]
    POOL --> PF["processFile(path)"]
    PF --> READ["openLog: reader closed by try-with-resources"]
    READ --> PARSE["RunRecord.parse(line)"]
    PARSE -->|"bad line or unknown type"| FAIL["IllegalStateException with file and line number"]
    PARSE --> APPLY["apply(record): switch with no default"]
    APPLY --> TOT["totals: ConcurrentHashMap, merge per line"]
    APPLY --> HELD["heldCases: LongAdder"]
    APPLY --> WARN["warnings: concurrent Set"]
    FAIL --> FUT["Future.get() in tally rethrows, job fails"]
    POOL --> WAIT["invokeAll with 1 minute timeout, then get() on every Future"]
    WAIT --> SUM["Sum totals and report"]
    TOT --> SUM
    HELD --> SUM
    WARN --> SUM
```

### Record kinds (how Rework is added safely)

```mermaid
classDiagram
    class RunRecord {
        <<sealed interface>>
        +line() String
        +id() String
        +cases() long
        +parse(text) RunRecord
    }
    class Standard {
        <<record>>
    }
    class QualityHold {
        <<record>>
    }
    class Rework {
        <<record, future>>
    }
    class BatchTally {
        +totals ConcurrentHashMap
        +heldCases LongAdder
        +warnings Set
        +apply(RunRecord)
        +processFile(Path)
        +tally(threads) long
    }
    RunRecord <|.. Standard
    RunRecord <|.. QualityHold
    RunRecord <|.. Rework
    BatchTally ..> RunRecord : apply() switches over every kind
```

Adding `Rework` means a new record, a `case` in `parse`, and a `case` in `apply`. The `switch` in `apply` has no `default`, so the build fails until the new kind has a counting rule. A log line with an unknown type fails the job instead of being skipped. `Rework` is shown as a future kind and does not exist in the code yet.

### Shared state and the tool used for each

| Shared field | Type | Why |
|---|---|---|
| `totals` | `ConcurrentHashMap<String, Long>` with `merge` | One atomic read-add-write per line |
| `heldCases` | `LongAdder` | Many threads adding to one number without a lock |
| `warnings` | `ConcurrentHashMap.newKeySet()` | Atomic add-if-absent |

## Documentation

| File | What it holds |
|---|---|
| `DIAGNOSIS.md` | The check-in written before any code change, then the full diagnosis and the before and after stress table |
| `DESIGN.md` | Each design decision, the alternative rejected and why, and the steps to add Rework |
| `NOTES.md` | A step-by-step log of the work, for study and for the live review |

## What to hand in

See the lab brief: DIAGNOSIS.md, committed before your first code change and using the
stress results as evidence; a corrected version that is right under load, with before and
after stress results; a short design rationale; and one improvement. You will talk
through your work in a live review.
